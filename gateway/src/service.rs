mod journal;
mod state;

use crate::{
    local_gateway::{self, LocalGateway, Unreachable},
    tui::{self, Card, Output, Tone, indicator},
};
use anyhow::{Context, Result, ensure};
use clap::{Parser, Subcommand};
use serde::Serialize;
use serde_json::json;
use state::State;
use std::{
    env, fs,
    io::{self, Write},
    os::unix::ffi::OsStrExt,
    path::{Path, PathBuf},
    process::{ExitStatus, Output as ProcessOutput},
    time::{Duration, SystemTime},
};
use tokio::{process::Command, time::Instant};

const UNIT: &str = "linebreak.service";
const RESTART_DELAY: Duration = Duration::from_secs(2);

#[derive(Subcommand)]
pub enum Action {
    /// Write and enable the Linux user unit. Leaves starting to the operator.
    #[command(after_help = "linebreak service install")]
    Install,
    /// Stop, disable, and remove the Linux user unit.
    #[command(after_help = "linebreak service uninstall")]
    Uninstall,
    /// Start the user unit and check that its HTTP gateway is ready.
    #[command(after_help = "linebreak service start")]
    Start,
    /// Stop the user unit.
    #[command(after_help = "linebreak service stop")]
    Stop,
    /// Restart the user unit and check that its HTTP gateway is ready.
    #[command(after_help = "linebreak service restart")]
    Restart,
    /// Request that the running gateway reload configuration via SIGHUP.
    #[command(after_help = "linebreak service reload")]
    Reload,
    /// Show user unit state and live gateway information.
    #[command(after_help = "linebreak service status\nlinebreak --json service status")]
    Status,
    /// Enable autostart without starting the user unit.
    #[command(after_help = "linebreak service enable")]
    Enable,
    /// Disable autostart without stopping the user unit.
    #[command(after_help = "linebreak service disable")]
    Disable,
    /// Read the user service journal.
    #[command(
        after_help = "linebreak service logs -n 30\nlinebreak service logs -f\nlinebreak --json service logs --lines 5"
    )]
    Logs {
        #[arg(short = 'n', long, value_name = "N")]
        /// Number of recent lines. Defaults to all lines, or the last 10 with follow.
        lines: Option<usize>,
        #[arg(short, long)]
        /// Keep streaming new log entries until interrupted.
        follow: bool,
    },
}
fn quoted(value: &str) -> Result<String> {
    ensure!(
        !value.chars().any(char::is_control),
        "control character in systemd directive"
    );
    Ok(format!(
        "\"{}\"",
        value
            .replace('\\', "\\\\")
            .replace('"', "\\\"")
            .replace('%', "%%")
    ))
}
fn argument(path: &Path) -> Result<String> {
    // ExecStart expands dollars. Environment= only expands systemd specifiers.
    Ok(quoted(path.to_str().context("systemd paths must be UTF-8")?)?.replace('$', "$$"))
}
fn unit(exe: &Path, config: Option<&Path>, path: &str) -> Result<String> {
    let environment = quoted(&format!("PATH={path}"))?;
    let mut start = format!("{} serve", argument(exe)?);
    if let Some(path) = config {
        start.push_str(&format!(" --config {}", argument(path)?));
    }
    Ok(format!(
        "[Unit]\nDescription=LiNEBREAK gateway\n\n[Service]\nEnvironment={environment}\nEnvironmentFile=-%h/.linebreak/env\nExecStart={start}\nExecReload=/bin/kill -HUP $MAINPID\nRestart=on-failure\nRestartSec={}\n\n[Install]\nWantedBy=default.target\n",
        RESTART_DELAY.as_secs()
    ))
}
async fn systemctl(args: &[&str]) -> Result<ProcessOutput> {
    let output = Command::new("systemctl")
        .arg("--user")
        .args(args)
        .env("LC_ALL", "C")
        .output()
        .await
        .context("could not run systemctl --user")?;
    Ok(output)
}

async fn show() -> Result<State> {
    query_state()
        .await?
        .context("no systemd user manager is running")
}

async fn query_state() -> Result<Option<State>> {
    let mut args = vec!["show", UNIT, "--no-pager", "--timestamp=unix"];
    for field in state::PROPERTIES {
        args.extend(["--property", field]);
    }
    let output = match systemctl(&args).await {
        Ok(output) => output,
        Err(error)
            if error
                .downcast_ref::<io::Error>()
                .is_some_and(|e| e.kind() == io::ErrorKind::NotFound) =>
        {
            return Ok(None);
        }
        Err(error) => return Err(error),
    };
    let stderr = String::from_utf8_lossy(&output.stderr);
    if stderr.lines().any(|line| {
        line.starts_with("Failed to connect to ")
            && (line.ends_with("No medium found")
                || line.ends_with("No such file or directory")
                || line.ends_with("Connection refused"))
    }) {
        return Ok(None);
    }
    let properties =
        State::parse(std::str::from_utf8(&output.stdout).context("invalid systemctl properties")?);
    ensure!(
        output.status.success()
            || properties
                .as_ref()
                .is_ok_and(|state| state.load_state == "not-found"),
        "could not query the LiNEBREAK user unit ({})",
        output.status
    );
    properties.map(Some)
}

fn action_code(status: ExitStatus) -> u8 {
    status
        .code()
        .and_then(|code| u8::try_from(code).ok())
        .unwrap_or(1)
}

async fn checked(args: &[&str]) -> Result<()> {
    let status = systemctl(args).await?.status;
    ensure!(status.success(), "systemctl {} failed ({status})", args[0]);
    Ok(())
}

fn gateway_config(explicit: Option<PathBuf>, pid: Option<u32>) -> Result<PathBuf> {
    if explicit.is_some() {
        return crate::config_path(explicit);
    }
    if let Some(pid) = pid
        && let Ok(args) = fs::read(format!("/proc/{pid}/cmdline"))
        && let Ok(cli) = crate::cli::Cli::try_parse_from(
            args.strip_suffix(&[0])
                .unwrap_or(&args)
                .split(|&byte| byte == 0)
                .map(std::ffi::OsStr::from_bytes),
        )
        && let Some(path) = cli.config
    {
        let path = if path.is_absolute() {
            path
        } else {
            fs::read_link(format!("/proc/{pid}/cwd"))?.join(path)
        };
        return Ok(path);
    }
    crate::config::default_config()
}

async fn status(config: Option<PathBuf>, out: &Output) -> Result<u8> {
    let state = show().await?;
    let code = state.exit_code();
    let mut card = Card::new("LiNEBREAK service");
    let (label, tone) = state.status();
    card.field("Status", label, tone);
    let uptime = state.uptime(SystemTime::now());
    if let Some(ref uptime) = uptime {
        card.field("Uptime", uptime, Tone::Plain);
    }
    let (autostart, tone) = match state.unit_file_state.as_str() {
        "enabled" => ("Enabled", Tone::Green),
        "enabled-runtime" => ("Enabled for this boot", Tone::Green),
        "disabled" => ("Disabled", Tone::Dim),
        "masked" | "masked-runtime" => ("Masked", Tone::Amber),
        "" => ("Unknown", Tone::Dim),
        other => (other, Tone::Dim),
    };
    card.field(
        "Autostart",
        format!("{} {}", indicator(tone), tui::clean(autostart)),
        tone,
    );
    for (name, value) in [
        ("PID", state.pid.map(|pid| pid.to_string())),
        ("RAM", state.memory_bytes.map(state::memory)),
        ("Tasks", state.tasks.map(|n| n.to_string())),
        ("Restarts", state.restarts.map(|n| n.to_string())),
    ] {
        if let Some(value) = value {
            card.field(name, value, Tone::Plain);
        }
    }
    if !state.unit_path.is_empty() {
        card.field("Unit", tui::clean(&state.unit_path), Tone::Cyan);
    }

    let mut info = None;
    let mut harnesses = None;
    let mut listen = None;
    let mut gateway_error = None;
    if code == 0 {
        match gateway_config(config, state.pid).and_then(|path| LocalGateway::from_config(&path)) {
            Ok(gateway) => {
                match gateway.info().await {
                    Ok(value) if state.pid == Some(value.pid) => {
                        info = Some(value);
                        match gateway.harnesses().await {
                            Ok(value) => harnesses = Some(value),
                            Err(err) => gateway_error = Some(err.to_string()),
                        }
                    }
                    Ok(_) => {
                        gateway_error =
                            Some("The gateway HTTP PID does not match the user unit.".into())
                    }
                    Err(err) => gateway_error = Some(err.to_string()),
                }
                listen = Some(gateway.listen.to_string());
                gateway.add_info(&mut card, info.as_ref());
            }
            Err(err) => gateway_error = Some(err.to_string()),
        }
    }
    if let Some(ref harnesses) = harnesses {
        local_gateway::add_harnesses(&mut card, harnesses);
    }
    if let Some(ref warning) = gateway_error {
        card.line(format!("◐ {}", tui::clean(warning)), Tone::Amber);
    }

    let recent_errors = if state.active_state == "failed" {
        card.section("Recent Error");
        let entries = journal::recent_errors().await;
        match &entries {
            Ok(entries) if !entries.is_empty() => {
                for entry in entries {
                    card.line(entry.text(), Tone::Red);
                }
            }
            Ok(_) => card.line("No error-priority entries in the user journal.", Tone::Dim),
            Err(_) => card.line("Could not read the user journal.", Tone::Amber),
        }
        card.line(
            "Run `linebreak service logs -n 30` for details.",
            Tone::Cyan,
        );
        entries.ok()
    } else {
        None
    };
    out.result(
        &json!({
            "unit": UNIT, "state": state, "uptime": uptime, "exitCode": code,
            "listen": listen, "info": info, "harnesses": harnesses, "gatewayError": gateway_error,
            "recentErrors": recent_errors,
        }),
        &card,
    )?;
    Ok(code)
}

struct Control {
    verb: &'static str,
    expected: &'static str,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ControlResult {
    action: &'static str,
    ok: bool,
    pub state: Option<State>,
    pub ready_ms: Option<u128>,
    pub error: Option<String>,
    pub exit_code: u8,
}

impl Control {
    const RESTART: Self = Self {
        verb: "restart",
        expected: "active",
    };

    fn reached(&self, state: &State) -> bool {
        match self.verb {
            "enable" | "disable" => state.unit_file_state == self.expected,
            _ => state.active_state == self.expected,
        }
    }

    async fn execute(self, config: Option<PathBuf>) -> Result<ControlResult> {
        let started = Instant::now();
        let process = systemctl(&[self.verb, UNIT]).await?;
        let mut code = action_code(process.status);
        let mut failure = (!process.status.success())
            .then(|| format!("systemctl {} failed ({})", self.verb, process.status));
        let state = match show().await {
            Ok(state) => Some(state),
            Err(err) => {
                failure.get_or_insert_with(|| err.to_string());
                None
            }
        };
        let mut ready_ms = None;
        if failure.is_none()
            && let Some(state) = &state
        {
            if !self.reached(state) {
                failure = Some(format!("Expected {} after {}.", self.expected, self.verb));
            } else if matches!(self.verb, "start" | "restart") {
                match readiness(config, state, started).await {
                    Ok(()) => ready_ms = Some(started.elapsed().as_millis()),
                    Err(err) => failure = Some(err.to_string()),
                }
            }
        }
        if failure.is_some() {
            code = code.max(1);
        }
        Ok(ControlResult {
            action: self.verb,
            ok: code == 0,
            state,
            ready_ms,
            error: failure,
            exit_code: code,
        })
    }
}

impl ControlResult {
    fn write(&self, out: &Output) -> io::Result<()> {
        let mut card = Card::new("LiNEBREAK service");
        card.field("Action", self.action, Tone::Cyan);
        if let Some(state) = &self.state {
            let (label, tone) = state.status();
            card.field("Status", label, tone);
            if matches!(self.action, "enable" | "disable") {
                card.field("Autostart", tui::clean(&state.unit_file_state), Tone::Plain);
            }
        }
        if let Some(failure) = &self.error {
            card.line(format!("✕ {}", tui::clean(failure)), Tone::Red);
            card.line("Run `linebreak service status` for details.", Tone::Cyan);
        } else if let Some(ms) = self.ready_ms {
            card.field("Result", format!("✓ HTTP ready in {ms} ms"), Tone::Green);
        } else {
            card.field("Result", "✓ Success", Tone::Green);
        }
        out.result(self, &card)
    }
}

pub async fn restart_if_running(
    config: Option<PathBuf>,
    on_restart: impl FnOnce() -> io::Result<()>,
) -> Result<Option<ControlResult>> {
    if query_state()
        .await?
        .is_some_and(|state| state.exit_code() == 0)
    {
        on_restart()?;
        return Control::RESTART.execute(config).await.map(Some);
    }
    Ok(None)
}

/// Returns true only when this exact process is the active MainPID of `linebreak.service`.
pub async fn is_current_process_managed() -> bool {
    let pid = std::process::id();
    query_state()
        .await
        .ok()
        .flatten()
        .is_some_and(|state| state.exit_code() == 0 && state.pid == Some(pid))
}

/// Requests a non-blocking systemd restart so the gateway can finish flushing its HTTP response
/// before systemd stops this process and starts the newly installed binary.
pub async fn restart_nonblocking() -> Result<()> {
    checked(&["restart", "--no-block", UNIT]).await
}

pub async fn stop_nonblocking() -> Result<()> {
    checked(&["stop", "--no-block", UNIT]).await
}

/// If a queued stop or restart is canceled and this process survives, it can accept work again.
pub async fn wait_for_unit_job_to_clear() {
    loop {
        let output = systemctl(&["show", UNIT, "--property=Job", "--value"]).await;
        if output.is_ok_and(|output| {
            output.status.success() && output.stdout.iter().all(u8::is_ascii_whitespace)
        }) {
            return;
        }
        tokio::time::sleep(RESTART_DELAY).await;
    }
}

async fn readiness(config: Option<PathBuf>, state: &State, started: Instant) -> Result<()> {
    let gateway = LocalGateway::from_config(&gateway_config(config, state.pid)?)?;
    let mut pid = state.pid;
    let period = state
        .restart_delay
        .filter(|delay| !delay.is_zero())
        .unwrap_or(RESTART_DELAY);
    let poll = async {
        loop {
            match gateway.info().await {
                Ok(info) => {
                    ensure!(
                        pid == Some(info.pid),
                        "the gateway HTTP PID does not match the user unit"
                    );
                    return Ok(());
                }
                Err(err) if err.is::<Unreachable>() => {
                    tokio::time::sleep(period).await;
                    let current = show().await?;
                    ensure!(
                        current.exit_code() == 0,
                        "the user unit stopped before the gateway was ready"
                    );
                    pid = current.pid;
                }
                Err(err) => return Err(err),
            }
        }
    };
    if let Some(deadline) = state
        .start_timeout
        .and_then(|timeout| started.checked_add(timeout))
    {
        tokio::time::timeout_at(deadline, poll)
            .await
            .context("the HTTP gateway was not ready within the unit's TimeoutStartSec")?
    } else {
        poll.await
    }
}

pub async fn manage(action: Action, config: Option<PathBuf>, out: &Output) -> Result<u8> {
    let control = match action {
        Action::Status => return status(config, out).await,
        Action::Logs { lines, follow } => return journal::show(lines, follow, out).await,
        Action::Install | Action::Uninstall => return install(action, config, out).await,
        Action::Start => Control {
            verb: "start",
            expected: "active",
        },
        Action::Stop => Control {
            verb: "stop",
            expected: "inactive",
        },
        Action::Restart => Control::RESTART,
        Action::Reload => Control {
            verb: "reload",
            expected: "active",
        },
        Action::Enable => Control {
            verb: "enable",
            expected: "enabled",
        },
        Action::Disable => Control {
            verb: "disable",
            expected: "disabled",
        },
    };
    let result = control.execute(config).await?;
    result.write(out)?;
    Ok(result.exit_code)
}

async fn install(action: Action, config: Option<PathBuf>, out: &Output) -> Result<u8> {
    let path = PathBuf::from(env::var_os("HOME").context("HOME is unset")?)
        .join(".config/systemd/user/linebreak.service");
    let label = if matches!(action, Action::Install) {
        let cfg = config.map(std::path::absolute).transpose()?;
        let text = unit(
            &env::current_exe()?.canonicalize()?,
            cfg.as_deref(),
            &env::var("PATH").context("install requires a UTF-8 PATH")?,
        )?;
        let dir = path.parent().context("missing user unit directory")?;
        fs::create_dir_all(dir)?;
        let mut file = tempfile::NamedTempFile::new_in(dir)?;
        file.write_all(text.as_bytes())?;
        file.persist(&path).map_err(|error| error.error)?;
        checked(&["daemon-reload"]).await?;
        checked(&["enable", UNIT]).await?;
        "Installed and enabled"
    } else {
        if path.try_exists()? {
            checked(&["stop", UNIT]).await?;
            checked(&["disable", UNIT]).await?;
            fs::remove_file(&path)?;
        }
        checked(&["daemon-reload"]).await?;
        "Uninstalled"
    };
    let mut card = Card::new("LiNEBREAK service");
    card.field("Unit", tui::clean(&path.to_string_lossy()), Tone::Cyan);
    card.field("Result", format!("✓ {label}"), Tone::Green);
    out.result(&json!({"unit":path,"result":label}), &card)?;
    Ok(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn install_format() {
        let text = unit(
            Path::new("/test dir/100%/linebreak"),
            Some(Path::new("/config/$dir/c.toml")),
            "/bin",
        )
        .unwrap();
        assert_eq!(
            text,
            "[Unit]\nDescription=LiNEBREAK gateway\n\n[Service]\nEnvironment=\"PATH=/bin\"\nEnvironmentFile=-%h/.linebreak/env\nExecStart=\"/test dir/100%%/linebreak\" serve --config \"/config/$$dir/c.toml\"\nExecReload=/bin/kill -HUP $MAINPID\nRestart=on-failure\nRestartSec=2\n\n[Install]\nWantedBy=default.target\n"
        );
        assert!(
            unit(Path::new("/bin/linebreak"), None, "/bin")
                .unwrap()
                .contains("ExecStart=\"/bin/linebreak\" serve\n")
        );
        assert!(
            unit(
                Path::new("/bin/linebreak"),
                Some(Path::new("/x\nExecStart=foo")),
                "/bin"
            )
            .is_err()
        );
    }
}
