use crate::{
    service::Action,
    tui::{Card, Color, Output, Tone},
};
use anyhow::{Context, Result};
use clap::{CommandFactory, Parser, Subcommand};
use serde::Serialize;
use serde_json::json;
use std::{io::Write, path::PathBuf};

#[derive(Parser)]
#[command(
    disable_help_flag = true,
    disable_version_flag = true,
    disable_help_subcommand = true,
    about = "LiNEBREAK HTTP and SSE gateway",
    after_help = "linebreak serve\nlinebreak pair --name Workstation\nlinebreak update --check\nlinebreak service status\nlinebreak --json harnesses"
)]
pub struct Cli {
    #[arg(
        long,
        global = true,
        value_name = "PATH",
        help = "Config file. Defaults to ~/.linebreak/config.toml."
    )]
    pub config: Option<PathBuf>,
    #[arg(long, global = true, value_enum, default_value_t)]
    /// Color policy. Auto uses the stdout TTY. NO_COLOR disables ANSI colors.
    pub color: Color,
    #[arg(long, global = true)]
    /// Print JSON. Service logs stream one JSON object per line.
    pub json: bool,
    #[arg(long, global = true)]
    /// Enable the local mock echo harness when serving.
    pub enable_mock: bool,
    #[command(subcommand)]
    pub command: Option<Command>,
}

#[derive(Subcommand)]
pub enum Command {
    /// Start the gateway in the foreground.
    #[command(
        after_help = "linebreak serve\nlinebreak serve --config /path/to/config.toml --enable-mock"
    )]
    Serve,
    /// Create a single-use Android pairing link.
    #[command(
        after_help = "linebreak pair\nlinebreak pair --name Workstation --ttl 600\nlinebreak pair --no-qr"
    )]
    Pair {
        #[arg(long, value_name = "LABEL")]
        /// Name shown in the Android app and pairing page. Defaults to the hostname in the app.
        name: Option<String>,
        #[arg(long, value_name = "SECS", default_value_t = 300)]
        /// Seconds before the single-use pairing code expires.
        ttl: u64,
        #[arg(long, conflicts_with = "no_qr")]
        /// Print the QR matrix even when the terminal is narrower than the matrix.
        qr: bool,
        #[arg(long)]
        /// Print only the pairing link, without the QR matrix.
        no_qr: bool,
    },
    /// Show the live gateway version, addresses, and harness readiness.
    #[command(
        after_help = "linebreak status\nlinebreak --config /path/to/config.toml --json status"
    )]
    Status,
    /// List harnesses reported by the running gateway.
    #[command(after_help = "linebreak harnesses\nlinebreak harnesses --json")]
    Harnesses,
    /// Check for and install the latest Linux release.
    #[command(
        after_help = "linebreak update\nlinebreak update --check\nlinebreak update --no-restart\nlinebreak update --force"
    )]
    Update(crate::update::Options),
    /// Manage the Linux user service.
    #[command(
        after_help = "linebreak service status\nlinebreak service install --config /path/to/config.toml\nlinebreak service logs -n 30\nlinebreak service logs --follow"
    )]
    Service {
        #[command(subcommand)]
        action: Option<Action>,
    },
    /// Inspect gateway configuration.
    #[command(
        after_help = "linebreak config check\nlinebreak config check --config /path/to/config.toml"
    )]
    Config {
        #[command(subcommand)]
        action: Option<ConfigAction>,
    },
    /// Show help for the CLI or a specific command.
    #[command(after_help = "linebreak help\nlinebreak help pair\nlinebreak help service logs")]
    Help {
        /// Command path. Omit for top-level help.
        #[arg(value_name = "COMMAND", num_args = 0..)]
        command: Vec<String>,
    },
    /// Print the binary version, build target, and protocol.
    #[command(after_help = "linebreak version\nlinebreak version --json")]
    Version,
}

#[derive(Subcommand)]
pub enum ConfigAction {
    /// Validate TOML, advertised addresses, and harness configuration.
    #[command(
        after_help = "linebreak config check\nlinebreak --config /path/to/config.toml config check"
    )]
    Check,
}

#[derive(Serialize)]
struct Entry {
    label: String,
    description: String,
}

fn options(command: &clap::Command, global: bool) -> Vec<Entry> {
    command
        .get_arguments()
        .filter(|a| a.is_global_set() == global)
        .map(|arg| {
            let mut labels = Vec::new();
            if let Some(short) = arg.get_short() {
                labels.push(format!("-{short}"));
            }
            if let Some(long) = arg.get_long() {
                labels.push(format!("--{long}"));
            }
            let mut label = labels.join(", ");
            if arg.get_action().takes_values() {
                if !label.is_empty() {
                    label.push(' ');
                }
                let values = arg.get_possible_values();
                let name = arg
                    .get_value_names()
                    .and_then(|names| names.first())
                    .map_or_else(
                        || arg.get_id().to_string().to_uppercase(),
                        ToString::to_string,
                    );
                if values.is_empty() {
                    label.push_str(&format!("<{name}>"));
                } else {
                    label.push_str(&format!(
                        "<{}>",
                        values
                            .iter()
                            .map(|v| v.get_name())
                            .collect::<Vec<_>>()
                            .join("|")
                    ));
                }
            }
            let mut description = arg.get_help().map(ToString::to_string).unwrap_or_default();
            if !description.is_empty() && !description.ends_with('.') {
                description.push('.');
            }
            if matches!(arg.get_action(), clap::ArgAction::SetTrue) {
                description.push_str(" Off by default.");
            } else if let Some(default) = arg.get_default_values().first() {
                description.push_str(&format!(" Default: {}.", default.to_string_lossy()));
            }
            Entry { label, description }
        })
        .collect()
}

fn add_section(card: &mut Card, title: &str, entries: &[Entry]) {
    if !entries.is_empty() {
        card.section(title);
        for entry in entries {
            card.field(&entry.label, &entry.description, Tone::Plain);
        }
    }
}

pub fn help(path: &[String], out: &Output) -> Result<()> {
    let mut tree = Cli::command();
    tree.build();
    let mut command = &tree;
    for name in path {
        command = command
            .find_subcommand(name)
            .context("unknown help topic; run linebreak help for available commands")?;
    }
    let mut command = command.clone();
    let usage = command.render_usage().to_string();
    let usage = usage.strip_prefix("Usage: ").unwrap_or(&usage);
    let about = command
        .get_about()
        .map(ToString::to_string)
        .unwrap_or_default();
    let title = if path.is_empty() {
        "LiNEBREAK".into()
    } else {
        format!("linebreak {}", path.join(" "))
    };
    let mut card = Card::new(&title);
    card.line(&about, Tone::Plain);
    card.section("Usage");
    card.line(usage, Tone::Cyan);
    let commands: Vec<_> = command
        .get_subcommands()
        .map(|sub| Entry {
            label: sub.get_name().into(),
            description: sub.get_about().map(ToString::to_string).unwrap_or_default(),
        })
        .collect();
    add_section(&mut card, "Commands", &commands);
    let own_options = options(&command, false);
    add_section(&mut card, "Options", &own_options);
    let subcommand_options: Vec<_> = command
        .get_subcommands()
        .filter(|_| !path.is_empty())
        .map(|sub| (sub.get_name(), options(sub, false)))
        .filter(|(_, own)| !own.is_empty())
        .collect();
    for (sub, options) in &subcommand_options {
        add_section(&mut card, &format!("{sub} options"), options);
    }
    let globals = options(&tree, true);
    add_section(&mut card, "Global options", &globals);
    let examples = command
        .get_after_help()
        .map(ToString::to_string)
        .unwrap_or_default();
    card.section("Examples");
    for example in examples.lines() {
        card.line(example, Tone::Cyan);
    }
    out.result(&json!({
        "command": title, "description": about, "usage": usage, "commands": commands,
        "options": own_options, "subcommandOptions": subcommand_options, "globalOptions": globals,
        "examples": examples.lines().collect::<Vec<_>>()
    }), &card)?;
    Ok(())
}

pub fn version(out: &Output) -> Result<()> {
    let version = env!("CARGO_PKG_VERSION");
    let target = env!("LINEBREAK_TARGET");
    let protocol = "V2 HTTP/SSE · ACP v1";
    let mut card = Card::new("LiNEBREAK version");
    card.field("Version", version, Tone::Plain);
    card.field("Target", target, Tone::Plain);
    card.field("Protocol", protocol, Tone::Cyan);
    out.result(
        &json!({"version": version, "target": target, "protocol": protocol}),
        &card,
    )?;
    Ok(())
}

pub fn pair(
    out: &Output,
    path: PathBuf,
    name: Option<String>,
    ttl: u64,
    qr: bool,
    no_qr: bool,
) -> Result<()> {
    let config = crate::config::Config::load(&path)?;
    let db = crate::store::open(&config.data_dir(&path)?)?;
    let link = crate::store::issue(&config, &db, name, ttl)?;
    if out.json {
        out.json_line(&json!({"link": link, "ttlSeconds": ttl}))?;
    } else if no_qr {
        writeln!(std::io::stdout().lock(), "{link}")?;
    } else {
        let mut card = Card::new("LiNEBREAK pairing");
        card.field("Code", "✓ Single use", Tone::Green);
        card.field("Expires", format!("in {ttl}s"), Tone::Plain);
        card.line("Scan or copy the link below.", Tone::Cyan);
        out.result(&(), &card)?;
        crate::pairing_qr::print(&link, qr, out)?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn parses_help_version_and_global_options() {
        let parse = |args: &[&str]| {
            Cli::try_parse_from(std::iter::once("linebreak").chain(args.iter().copied()))
        };
        assert!(parse(&[]).unwrap().command.is_none());
        for command in [&[][..], &["pair"], &["service"], &["update"]] {
            let args = ["help"]
                .into_iter()
                .chain(command.iter().copied())
                .collect::<Vec<_>>();
            assert!(
                matches!(parse(&args).unwrap().command, Some(Command::Help { command: actual }) if actual == command)
            );
        }
        let cli = parse(&["version", "--color=never", "--json"]).unwrap();
        assert!(matches!(cli.command, Some(Command::Version)));
        assert!(matches!(cli.color, Color::Never));
        assert!(cli.json);
        for flag in ["-h", "--help", "-V", "--version"] {
            assert!(parse(&[flag]).is_err());
            assert!(parse(&["pair", flag]).is_err());
            assert!(parse(&["update", flag]).is_err());
        }
    }

    #[test]
    fn parses_update_flags() {
        let parse = |args: &[&str]| {
            let cli = Cli::try_parse_from(
                ["linebreak", "update"]
                    .into_iter()
                    .chain(args.iter().copied()),
            )
            .unwrap();
            let Some(Command::Update(options)) = cli.command else {
                panic!("expected update");
            };
            (options.check, options.force, options.no_restart)
        };
        assert_eq!(parse(&[]), (false, false, false));
        assert_eq!(parse(&["--check"]), (true, false, false));
        assert_eq!(parse(&["--force", "--no-restart"]), (false, true, true));
    }
}
