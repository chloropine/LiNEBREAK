use crate::{
    service,
    store::Gateway,
    tui::{self, Output, Tone},
};
use anyhow::{Context, Result, ensure};
use axum::{
    Json, Router,
    extract::{Query, State},
    http::StatusCode as HttpStatus,
    response::{IntoResponse, Response},
    routing::get,
};
use clap::Args;
use flate2::read::GzDecoder;
use reqwest::{Client, RequestBuilder, Response as ReqwestResponse, StatusCode, header::ACCEPT};
use semver::Version;
use serde::{Deserialize, Serialize};
use serde_json::json;
use sha2::{Digest, Sha256};
use std::{
    env,
    ffi::OsStr,
    fs::{self, File, Permissions},
    io::{self, IsTerminal, Seek, Write},
    os::unix::fs::PermissionsExt,
    path::{Path, PathBuf},
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant, SystemTime, UNIX_EPOCH},
};
use tempfile::NamedTempFile;
use unicode_width::UnicodeWidthStr;

const API: &str = "https://api.github.com/repos/chloropine/LiNEBREAK/releases";
const DOWNLOADS: &str = "https://github.com/chloropine/LiNEBREAK/releases/download";
const CURRENT: &str = env!("CARGO_PKG_VERSION");
const UPDATE_CHECK_TTL_SECS: i64 = 24 * 60 * 60;
const NO_UPDATE_CHECK_ENV: &str = "LINEBREAK_NO_UPDATE_CHECK";

pub struct UpdateNotice {
    pub current: Version,
    pub latest: Version,
}

impl UpdateNotice {
    pub fn message(&self) -> String {
        format!(
            "Update available: v{} -> v{}. Run `linebreak update` to upgrade.",
            self.current, self.latest
        )
    }
}

#[derive(Serialize, Deserialize)]
struct UpdateCache {
    checked_at: i64,
    latest: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    notes: Option<String>,
}

fn disabled_by_env_value(value: Option<&OsStr>) -> bool {
    let Some(value) = value.and_then(OsStr::to_str) else {
        return false;
    };
    let trimmed = value.trim();
    !trimmed.is_empty() && trimmed != "0" && !trimmed.eq_ignore_ascii_case("false")
}

fn update_check_disabled() -> bool {
    disabled_by_env_value(env::var_os(NO_UPDATE_CHECK_ENV).as_deref())
}

fn cache_path(config: Option<&Path>) -> Option<PathBuf> {
    let parent = match config {
        Some(path) => path.parent()?.to_path_buf(),
        None => crate::config::default_config()
            .ok()?
            .parent()?
            .to_path_buf(),
    };
    Some(parent.join("update-check.json"))
}

fn now_unix_secs() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs() as i64
}

fn read_fresh_cache_entry(path: &Path, now_secs: i64) -> Option<(Version, Option<String>)> {
    let raw = fs::read_to_string(path).ok()?;
    let cache: UpdateCache = serde_json::from_str(&raw).ok()?;
    if now_secs < cache.checked_at || now_secs - cache.checked_at >= UPDATE_CHECK_TTL_SECS {
        return None;
    }
    Some((release_version(&cache.latest).ok()?, cache.notes))
}

fn read_fresh_cache(path: &Path, now_secs: i64) -> Option<Version> {
    read_fresh_cache_entry(path, now_secs).map(|(version, _)| version)
}

fn write_cache(path: &Path, now_secs: i64, latest: &Version) {
    write_cache_with_notes(path, now_secs, latest, None);
}

fn write_cache_with_notes(path: &Path, now_secs: i64, latest: &Version, notes: Option<&str>) {
    let Some(parent) = path.parent() else {
        return;
    };
    if fs::create_dir_all(parent).is_err() {
        return;
    }
    let Ok(mut staged) = NamedTempFile::with_prefix_in(".update-check-", parent) else {
        return;
    };
    let payload = UpdateCache {
        checked_at: now_secs,
        latest: latest.to_string(),
        notes: notes
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned),
    };
    let Ok(bytes) = serde_json::to_vec(&payload) else {
        return;
    };
    if staged.write_all(&bytes).is_err() {
        return;
    }
    let _ = staged
        .as_file()
        .set_permissions(Permissions::from_mode(0o600));
    let _ = staged.as_file().sync_all();
    let _ = staged.persist(path);
}

fn notice_for_versions(current: &Version, latest: &Version) -> Option<UpdateNotice> {
    latest
        .cmp_precedence(current)
        .is_gt()
        .then(|| UpdateNotice {
            current: current.clone(),
            latest: latest.clone(),
        })
}

async fn fetch_latest_version(timeout: Duration) -> Result<Version> {
    let http = Client::builder()
        .https_only(true)
        .timeout(timeout)
        .user_agent(concat!("linebreak/", env!("CARGO_PKG_VERSION")))
        .build()?;
    let release = latest_release(&http).await?;
    release_version(&release.tag_name)
}

pub async fn check_for_notice(config: Option<&Path>, timeout: Duration) -> Option<UpdateNotice> {
    if update_check_disabled() {
        return None;
    }
    let current = Version::parse(CURRENT).ok()?;
    let now_secs = now_unix_secs();
    let cache = cache_path(config);
    if let Some(ref path) = cache
        && let Some(latest) = read_fresh_cache(path, now_secs)
    {
        return notice_for_versions(&current, &latest);
    }
    let latest = fetch_latest_version(timeout).await.ok()?;
    if let Some(ref path) = cache {
        write_cache(path, now_secs, &latest);
    }
    notice_for_versions(&current, &latest)
}

pub fn spawn_startup_check(config: Option<PathBuf>) {
    if update_check_disabled() {
        return;
    }
    tokio::spawn(async move {
        if let Some(notice) = check_for_notice(config.as_deref(), Duration::from_secs(5)).await {
            tracing::info!(
                current = %notice.current,
                latest = %notice.latest,
                "{}",
                notice.message()
            );
        }
    });
}

pub async fn maybe_notify_cli(config: Option<&Path>, out: &Output) {
    if out.json || !io::stderr().is_terminal() || update_check_disabled() {
        return;
    }
    if let Some(notice) = check_for_notice(config, Duration::from_secs(2)).await {
        let _ = writeln!(
            io::stderr().lock(),
            "{}",
            out.paint(Tone::Amber, &format!("! {}", notice.message()))
        );
    }
}

#[derive(Args)]
pub struct Options {
    #[arg(long)]
    /// Show the installed and latest versions without downloading assets.
    pub check: bool,
    #[arg(long)]
    /// Install the latest release even when running an equal or newer version.
    pub force: bool,
    #[arg(long)]
    /// Keep a running linebreak.service on its current binary.
    pub no_restart: bool,
}

#[derive(Deserialize)]
struct Release {
    tag_name: String,
    #[serde(default)]
    body: Option<String>,
    assets: Vec<Asset>,
}

#[derive(Deserialize)]
struct Asset {
    name: String,
    size: u64,
}

impl Release {
    fn asset(&self, name: &str) -> Result<&Asset> {
        self.assets
            .iter()
            .find(|asset| asset.name == name)
            .with_context(|| format!("Release {} is missing {name}.", self.tag_name))
    }
}

async fn latest_release(http: &Client) -> Result<Release> {
    let response = send(
        http.get(format!("{API}/latest"))
            .header(ACCEPT, "application/vnd.github+json"),
    )
    .await
    .context("Could not check the latest release")?;
    if response.status() == StatusCode::NOT_FOUND {
        anyhow::bail!("GitHub has no public LiNEBREAK release available.");
    }
    successful(&response, "latest release")?;
    response
        .json()
        .await
        .map_err(reqwest::Error::without_url)
        .context("Could not read the GitHub release")
}

async fn download(
    http: &Client,
    tag: &str,
    asset: &Asset,
    mut write: impl FnMut(&[u8], u64) -> Result<()>,
) -> Result<()> {
    let mut response = send(http.get(format!("{DOWNLOADS}/{tag}/{}", asset.name)))
        .await
        .with_context(|| format!("Could not download {}", asset.name))?;
    successful(&response, &asset.name)?;
    let mut received = 0;
    while let Some(chunk) = response
        .chunk()
        .await
        .map_err(reqwest::Error::without_url)
        .with_context(|| format!("Download interrupted for {}", asset.name))?
    {
        received += chunk.len() as u64;
        ensure!(
            received <= asset.size,
            "GitHub sent more bytes than expected for {}",
            asset.name
        );
        write(&chunk, received)?;
    }
    ensure!(
        received == asset.size,
        "Incomplete download of {}",
        asset.name
    );
    Ok(())
}

async fn send(request: RequestBuilder) -> reqwest::Result<ReqwestResponse> {
    // Redirects to GitHub's asset CDN can contain signed query parameters.
    request.send().await.map_err(reqwest::Error::without_url)
}

fn successful(response: &ReqwestResponse, label: &str) -> Result<()> {
    ensure!(
        response.status().is_success(),
        "GitHub returned {} for {label}.",
        response.status()
    );
    Ok(())
}

fn release_version(tag: &str) -> Result<Version> {
    Version::parse(tag.strip_prefix('v').unwrap_or(tag))
        .context("GitHub release tag is not a semantic version")
}

fn archive_name(arch: &str) -> Result<&'static str> {
    match arch {
        "x86_64" => Ok("linebreak-linux-x86_64.tar.gz"),
        "aarch64" => Ok("linebreak-linux-aarch64.tar.gz"),
        _ => anyhow::bail!("LiNEBREAK does not publish a Linux archive for {arch}."),
    }
}

fn parse_checksum(contents: &[u8], asset: &str) -> Result<[u8; 32]> {
    let text = std::str::from_utf8(contents).context("Release checksum is not UTF-8")?;
    let (hex, name) = text
        .trim_end_matches(['\r', '\n'])
        .split_once(' ')
        .context("Invalid SHA-256 checksum file")?;
    ensure!(
        hex.len() == 64
            && hex.bytes().all(|byte| byte.is_ascii_hexdigit())
            && (name.strip_prefix(' ') == Some(asset) || name.strip_prefix('*') == Some(asset)),
        "Invalid SHA-256 checksum entry for {asset}"
    );
    let mut digest = [0; 32];
    for (byte, offset) in digest.iter_mut().zip((0..hex.len()).step_by(2)) {
        *byte = u8::from_str_radix(&hex[offset..offset + 2], 16)?;
    }
    Ok(digest)
}

fn verify_checksum(expected: [u8; 32], actual: [u8; 32]) -> Result<()> {
    ensure!(
        actual == expected,
        "SHA-256 checksum mismatch. The installed binary was not changed."
    );
    Ok(())
}

fn stage_binary(archive: &mut File, staged: &mut NamedTempFile) -> Result<()> {
    archive.rewind()?;
    let mut tar = tar::Archive::new(GzDecoder::new(archive));
    let mut found = false;
    for entry in tar.entries()? {
        let mut entry = entry?;
        if entry.path_bytes().as_ref() != b"linebreak" {
            continue;
        }
        ensure!(
            !found && entry.header().entry_type().is_file(),
            "Invalid linebreak entry in the release archive"
        );
        ensure!(
            io::copy(&mut entry, staged)? > 0,
            "The release executable is empty"
        );
        found = true;
    }
    ensure!(found, "The release archive does not contain linebreak");
    staged
        .as_file()
        .set_permissions(Permissions::from_mode(0o755))?;
    staged.as_file().sync_all()?;
    Ok(())
}

async fn verify_binary(path: &Path, expected: &Version) -> Result<()> {
    #[derive(Deserialize)]
    struct Report {
        version: String,
    }
    let output = tokio::process::Command::new(path)
        .args(["version", "--json"])
        .env_clear()
        .output()
        .await
        .context("Could not run the downloaded binary's version command")?;
    ensure!(
        output.status.success(),
        "The downloaded binary failed its version check ({})",
        output.status
    );
    let report: Report = serde_json::from_slice(&output.stdout)
        .context("The downloaded binary did not report its version")?;
    ensure!(
        Version::parse(&report.version)? == *expected,
        "The downloaded binary's version does not match v{expected}"
    );
    Ok(())
}

async fn install_archive(
    archive: &mut File,
    mut staged: NamedTempFile,
    executable: &Path,
    version: &Version,
) -> Result<()> {
    stage_binary(archive, &mut staged)?;
    // Close the writable descriptor before executing the staged file.
    let staged = staged.into_temp_path();
    verify_binary(&staged, version).await?;
    staged
        .persist(executable)
        .with_context(|| format!("Could not replace {}", executable.display()))?;
    Ok(())
}

fn line(out: &Output, tone: Tone, text: &str) -> io::Result<()> {
    if !out.json {
        writeln!(io::stdout().lock(), "{}", out.paint(tone, text))?;
    }
    Ok(())
}

struct Progress<'a> {
    out: &'a Output,
    start: Instant,
    live: bool,
    previous: Option<u64>,
    width: usize,
}

impl<'a> Progress<'a> {
    fn new(out: &'a Output) -> Self {
        Self {
            out,
            start: Instant::now(),
            live: !out.json
                && io::stdout().is_terminal()
                && env::var("TERM").as_deref() != Ok("dumb"),
            previous: None,
            width: 0,
        }
    }

    fn draw(&mut self, received: u64, total: u64) -> io::Result<()> {
        if !self.live || total == 0 {
            return Ok(());
        }
        let percent = (u128::from(received) * 100 / u128::from(total)) as u64;
        if self.previous == Some(percent) {
            return Ok(());
        }
        self.previous = Some(percent);
        let rate = received as f64 / self.start.elapsed().as_secs_f64();
        let speed = if rate >= 1e6 {
            format!("{:.1} MB/s", rate / 1e6)
        } else {
            format!("{:.0} KB/s", rate / 1e3)
        };
        let mut metrics = format!(
            "{percent:3}%  {:.1}/{:.1} MB  {speed}",
            received as f64 / 1e6,
            total as f64 / 1e6
        );
        let cols = self
            .out
            .columns
            .unwrap_or(metrics.width() + 1)
            .saturating_sub(1);
        if metrics.width() > cols {
            metrics = format!("{percent}%");
        }
        if metrics.width() > cols {
            return Ok(());
        }
        let slots = cols.saturating_sub(metrics.width() + 2);
        let filled = slots * percent as usize / 100;
        let progress = if slots == 0 {
            metrics
        } else {
            format!(
                "{}{}  {metrics}",
                "━".repeat(filled),
                "─".repeat(slots - filled)
            )
        };
        let width = progress.width();
        let mut stdout = io::stdout().lock();
        write!(
            stdout,
            "\r{}{}",
            self.out.paint(Tone::Cyan, &progress),
            " ".repeat(self.width.saturating_sub(width))
        )?;
        self.width = width;
        stdout.flush()
    }
}

impl Drop for Progress<'_> {
    fn drop(&mut self) {
        if self.width > 0 {
            let _ = writeln!(io::stdout().lock());
        }
    }
}

pub async fn run(options: Options, config: Option<PathBuf>, out: &Output) -> Result<u8> {
    line(out, Tone::Cyan, "LiNEBREAK Update")?;
    line(out, Tone::Amber, "◐ Checking latest release")?;
    let http = Client::builder()
        .https_only(true)
        .user_agent(concat!("linebreak/", env!("CARGO_PKG_VERSION")))
        .build()?;
    let release = latest_release(&http).await?;
    let current = Version::parse(CURRENT)?;
    let latest = release_version(&release.tag_name)?;
    if let Some(path) = cache_path(config.as_deref()) {
        write_cache(&path, now_unix_secs(), &latest);
    }
    let available = latest.cmp_precedence(&current).is_gt();
    line(
        out,
        Tone::Plain,
        &format!("  Current v{current} → Latest v{latest}"),
    )?;

    if options.check || (!available && !options.force) {
        line(
            out,
            Tone::Green,
            if available {
                "✓ Update available"
            } else {
                "✓ Already up to date"
            },
        )?;
        if out.json {
            out.json_line(&json!({"current": CURRENT, "latest": latest.to_string(), "updateAvailable": available, "updated": false}))?;
        }
        return Ok(0);
    }

    ensure!(
        env::consts::OS == "linux",
        "The self-updater requires Linux."
    );
    let asset = release.asset(archive_name(env::consts::ARCH)?)?;
    let checksum = release.asset(&format!("{}.sha256", asset.name))?;
    let executable = env::current_exe()?.canonicalize()?;
    let parent = executable
        .parent()
        .context("Could not find the executable directory")?;
    let staged = NamedTempFile::with_prefix_in(".linebreak-update-", parent).with_context(|| format!(
        "Could not stage an update in {}. Install linebreak in ~/.local/bin or run with write access to this directory.",
        parent.display()
    ))?;

    line(out, Tone::Amber, "◐ Downloading archive")?;
    let mut archive = tempfile::tempfile()?;
    let mut digest = Sha256::new();
    {
        let mut progress = Progress::new(out);
        download(&http, &release.tag_name, asset, |chunk, received| {
            archive.write_all(chunk)?;
            digest.update(chunk);
            progress.draw(received, asset.size)?;
            Ok(())
        })
        .await?;
    }
    line(out, Tone::Amber, "◐ Verifying SHA-256")?;
    let mut checksum_bytes = Vec::new();
    download(&http, &release.tag_name, checksum, |chunk, _| {
        checksum_bytes.extend_from_slice(chunk);
        Ok(())
    })
    .await?;
    verify_checksum(
        parse_checksum(&checksum_bytes, &asset.name)?,
        digest.finalize().into(),
    )?;
    line(out, Tone::Green, "✓ SHA-256 verified")?;

    line(out, Tone::Amber, "◐ Installing binary")?;
    install_archive(&mut archive, staged, &executable, &latest).await?;
    line(
        out,
        Tone::Green,
        &format!(
            "✓ Installed v{latest} at {}",
            tui::clean(&executable.to_string_lossy())
        ),
    )?;

    let mut restart_error = None;
    let restart = if options.no_restart {
        line(out, Tone::Dim, "○ Service restart skipped (--no-restart)")?;
        None
    } else {
        match service::restart_if_running(config, || line(out, Tone::Amber, "◐ Restarting service"))
            .await
        {
            Ok(Some(result)) => {
                if let Some(state) = &result.state {
                    let (status, tone) = state.status();
                    line(out, tone, &format!("  linebreak.service · {status}"))?;
                }
                if let Some(ms) = result.ready_ms {
                    line(out, Tone::Green, &format!("✓ Gateway ready in {ms} ms"))?;
                }
                restart_error.clone_from(&result.error);
                Some(result)
            }
            Ok(None) => {
                line(
                    out,
                    Tone::Dim,
                    "○ No running user service needed restarting",
                )?;
                None
            }
            Err(error) => {
                restart_error = Some(error.to_string());
                None
            }
        }
    };
    if let Some(error) = &restart_error {
        line(
            out,
            Tone::Red,
            &format!(
                "✕ Binary installed. Service restart could not be verified. {}",
                tui::clean(error)
            ),
        )?;
        line(
            out,
            Tone::Cyan,
            "  Run `linebreak service status` for details.",
        )?;
    }
    let code = restart
        .as_ref()
        .map_or_else(|| u8::from(restart_error.is_some()), |r| r.exit_code);
    if out.json {
        out.json_line(&json!({
            "current": CURRENT, "latest": latest.to_string(), "updateAvailable": available,
            "updated": true, "path": executable, "service": restart, "serviceError": restart_error, "exitCode": code,
        }))?;
    }
    Ok(code)
}

#[derive(Deserialize, Default)]
struct StatusQuery {
    #[serde(default)]
    refresh: bool,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct ApplyUpdateRequest {
    #[serde(default)]
    allow_active_sessions: bool,
    #[serde(default)]
    force: bool,
}

pub(crate) struct InProgressGuard {
    flag: Arc<AtomicBool>,
    armed: bool,
}

impl InProgressGuard {
    pub(crate) fn try_acquire(flag: &Arc<AtomicBool>) -> Option<Self> {
        flag.compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
            .ok()
            .map(|_| Self {
                flag: flag.clone(),
                armed: true,
            })
    }

    fn disarm(&mut self) {
        self.armed = false;
    }
}

impl Drop for InProgressGuard {
    fn drop(&mut self) {
        if self.armed {
            self.flag.store(false, Ordering::SeqCst);
        }
    }
}

fn api_error(status: HttpStatus, tag: &str, message: impl Into<String>) -> Response {
    (
        status,
        Json(json!({"_tag": tag, "message": message.into()})),
    )
        .into_response()
}

fn check_stageable_executable() -> Result<PathBuf> {
    ensure!(
        env::consts::OS == "linux",
        "Remote self-update requires Linux."
    );
    archive_name(env::consts::ARCH)?;
    let executable = env::current_exe()?.canonicalize()?;
    let parent = executable
        .parent()
        .context("Could not find the executable directory.")?;
    let probe = NamedTempFile::with_prefix_in(".linebreak-update-probe-", parent).with_context(
        || {
            format!(
                "No write access to {}. Install linebreak in ~/.local/bin to enable remote updates.",
                parent.display()
            )
        },
    )?;
    drop(probe);
    Ok(executable)
}

async fn detect_restart_mode() -> &'static str {
    if service::is_current_process_managed().await {
        "systemd"
    } else if env::consts::OS == "linux" {
        "exec"
    } else {
        "unsupported"
    }
}

async fn status_handler(State(g): State<Gateway>, Query(q): Query<StatusQuery>) -> Response {
    let Ok((config_path, active_sessions)) = g
        .run(|c| Ok((c.config_path().to_path_buf(), c.active_sessions()?)))
        .await
    else {
        return api_error(
            HttpStatus::INTERNAL_SERVER_ERROR,
            "GatewayError",
            "Could not inspect gateway state.",
        );
    };
    let current = match Version::parse(CURRENT) {
        Ok(version) => version,
        Err(_) => {
            return api_error(
                HttpStatus::INTERNAL_SERVER_ERROR,
                "GatewayError",
                "Invalid gateway version.",
            );
        }
    };
    let in_progress = g.update_in_progress.load(Ordering::SeqCst);
    let can_self_update = check_stageable_executable().is_ok();
    let restart_mode = detect_restart_mode().await;
    let cache = cache_path(Some(&config_path));
    let now_secs = now_unix_secs();

    let (latest, notes) = if !q.refresh
        && let Some(ref path) = cache
        && let Some(cached) = read_fresh_cache_entry(path, now_secs)
    {
        cached
    } else {
        let http = match Client::builder()
            .https_only(true)
            .timeout(Duration::from_secs(10))
            .user_agent(concat!("linebreak/", env!("CARGO_PKG_VERSION")))
            .build()
        {
            Ok(client) => client,
            Err(_) => {
                return api_error(
                    HttpStatus::INTERNAL_SERVER_ERROR,
                    "GatewayError",
                    "Could not initialize HTTP client.",
                );
            }
        };
        let release = match latest_release(&http).await {
            Ok(release) => release,
            Err(error) => {
                tracing::info!(error = %error, "Gateway update check failed");
                return api_error(
                    HttpStatus::BAD_GATEWAY,
                    "UpdateCheckFailed",
                    "Could not check GitHub for updates.",
                );
            }
        };
        let latest = match release_version(&release.tag_name) {
            Ok(version) => version,
            Err(_) => {
                return api_error(
                    HttpStatus::BAD_GATEWAY,
                    "UpdateCheckFailed",
                    "GitHub returned an invalid release version.",
                );
            }
        };
        let notes = release
            .body
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_owned);
        if let Some(ref path) = cache {
            write_cache_with_notes(path, now_secs, &latest, notes.as_deref());
        }
        (latest, notes)
    };

    let available = latest.cmp_precedence(&current).is_gt();
    (
        HttpStatus::OK,
        Json(json!({
            "current": CURRENT,
            "latest": latest.to_string(),
            "updateAvailable": available,
            "canSelfUpdate": can_self_update,
            "restartMode": restart_mode,
            "inProgress": in_progress,
            "activeSessions": active_sessions,
            "notes": notes,
        })),
    )
        .into_response()
}

async fn apply_handler(
    State(g): State<Gateway>,
    body: Option<Json<ApplyUpdateRequest>>,
) -> Response {
    let req = body.map(|Json(v)| v).unwrap_or_default();
    let Some(mut guard) = InProgressGuard::try_acquire(&g.update_in_progress) else {
        return api_error(
            HttpStatus::CONFLICT,
            "UpdateInProgress",
            "An update is already in progress.",
        );
    };

    let (config_path, active_sessions) = match g
        .run(|c| {
            c.require_service_ready()?;
            Ok((c.config_path().to_path_buf(), c.active_sessions()?))
        })
        .await
    {
        Ok(state) => state,
        Err(fault) => return fault.into_response(),
    };

    if active_sessions > 0 && !req.allow_active_sessions {
        return (
            HttpStatus::CONFLICT,
            Json(json!({
                "_tag": "ActiveSessionsRunning",
                "message": "One or more agent sessions are currently running.",
                "activeSessions": active_sessions,
            })),
        )
            .into_response();
    }

    let executable = match check_stageable_executable() {
        Ok(path) => path,
        Err(error) => {
            return api_error(
                HttpStatus::UNPROCESSABLE_ENTITY,
                "SelfUpdateUnsupported",
                error.to_string(),
            );
        }
    };
    let parent = match executable.parent() {
        Some(dir) => dir,
        None => {
            return api_error(
                HttpStatus::UNPROCESSABLE_ENTITY,
                "SelfUpdateUnsupported",
                "Could not locate the gateway executable directory.",
            );
        }
    };
    let asset_name = match archive_name(env::consts::ARCH) {
        Ok(name) => name,
        Err(error) => {
            return api_error(
                HttpStatus::UNPROCESSABLE_ENTITY,
                "SelfUpdateUnsupported",
                error.to_string(),
            );
        }
    };

    let http = match Client::builder()
        .https_only(true)
        .connect_timeout(Duration::from_secs(15))
        .timeout(Duration::from_secs(75))
        .user_agent(concat!("linebreak/", env!("CARGO_PKG_VERSION")))
        .build()
    {
        Ok(client) => client,
        Err(_) => {
            return api_error(
                HttpStatus::INTERNAL_SERVER_ERROR,
                "GatewayError",
                "Could not initialize HTTP client.",
            );
        }
    };

    let release = match latest_release(&http).await {
        Ok(release) => release,
        Err(error) => {
            tracing::warn!(error = %error, "Remote gateway update failed to check release");
            return api_error(
                HttpStatus::BAD_GATEWAY,
                "UpdateCheckFailed",
                "Could not check GitHub for updates.",
            );
        }
    };
    let current = match Version::parse(CURRENT) {
        Ok(version) => version,
        Err(_) => {
            return api_error(
                HttpStatus::INTERNAL_SERVER_ERROR,
                "GatewayError",
                "Invalid gateway version.",
            );
        }
    };
    let latest = match release_version(&release.tag_name) {
        Ok(version) => version,
        Err(_) => {
            return api_error(
                HttpStatus::BAD_GATEWAY,
                "UpdateCheckFailed",
                "GitHub returned an invalid release version.",
            );
        }
    };
    if let Some(path) = cache_path(Some(&config_path)) {
        write_cache_with_notes(&path, now_unix_secs(), &latest, release.body.as_deref());
    }
    let available = latest.cmp_precedence(&current).is_gt();
    let restart_mode = detect_restart_mode().await;
    if !available && !req.force {
        return (
            HttpStatus::OK,
            Json(json!({
                "updated": false,
                "from": CURRENT,
                "to": latest.to_string(),
                "restarting": false,
                "restartMode": restart_mode,
                "pid": std::process::id(),
            })),
        )
            .into_response();
    }

    let asset = match release.asset(asset_name) {
        Ok(asset) => asset,
        Err(error) => {
            return api_error(
                HttpStatus::BAD_GATEWAY,
                "UpdateAssetMissing",
                error.to_string(),
            );
        }
    };
    let checksum = match release.asset(&format!("{asset_name}.sha256")) {
        Ok(asset) => asset,
        Err(error) => {
            return api_error(
                HttpStatus::BAD_GATEWAY,
                "UpdateAssetMissing",
                error.to_string(),
            );
        }
    };
    let staged = match NamedTempFile::with_prefix_in(".linebreak-update-", parent) {
        Ok(file) => file,
        Err(_) => {
            return api_error(
                HttpStatus::FORBIDDEN,
                "SelfUpdateUnsupported",
                format!("No write access to {}.", parent.display()),
            );
        }
    };

    let mut archive = match tempfile::tempfile() {
        Ok(file) => file,
        Err(_) => {
            return api_error(
                HttpStatus::INTERNAL_SERVER_ERROR,
                "GatewayError",
                "Could not create temporary download file.",
            );
        }
    };
    let mut digest = Sha256::new();
    if let Err(error) = download(&http, &release.tag_name, asset, |chunk, _| {
        archive.write_all(chunk)?;
        digest.update(chunk);
        Ok(())
    })
    .await
    {
        tracing::warn!(error = %error, "Remote gateway update download failed");
        return api_error(
            HttpStatus::BAD_GATEWAY,
            "UpdateDownloadFailed",
            "Could not download the gateway release archive.",
        );
    }

    let mut checksum_bytes = Vec::new();
    if let Err(error) = download(&http, &release.tag_name, checksum, |chunk, _| {
        checksum_bytes.extend_from_slice(chunk);
        Ok(())
    })
    .await
    {
        tracing::warn!(error = %error, "Remote gateway checksum download failed");
        return api_error(
            HttpStatus::BAD_GATEWAY,
            "UpdateDownloadFailed",
            "Could not download the release checksum.",
        );
    }
    let expected = match parse_checksum(&checksum_bytes, &asset.name) {
        Ok(expected) => expected,
        Err(_) => {
            return api_error(
                HttpStatus::BAD_GATEWAY,
                "UpdateChecksumMismatch",
                "The release checksum file is invalid.",
            );
        }
    };
    if verify_checksum(expected, digest.finalize().into()).is_err() {
        return api_error(
            HttpStatus::BAD_GATEWAY,
            "UpdateChecksumMismatch",
            "SHA-256 checksum mismatch. The installed binary was not changed.",
        );
    }

    if let Err(error) = install_archive(&mut archive, staged, &executable, &latest).await {
        tracing::warn!(error = %error, "Remote gateway binary install failed");
        return api_error(
            HttpStatus::INTERNAL_SERVER_ERROR,
            "UpdateInstallFailed",
            "Could not verify or replace the gateway binary.",
        );
    }

    let restarting = restart_mode == "systemd" || restart_mode == "exec";
    if restarting {
        guard.disarm();
        let gateway_handle = g.clone();
        let mode = restart_mode;
        let target_exe = executable.clone();
        tracing::info!(from = CURRENT, to = %latest, restart_mode = mode, "Installed gateway update; scheduling restart");
        tokio::spawn(async move {
            tokio::time::sleep(Duration::from_millis(300)).await;
            match mode {
                "systemd" => {
                    if let Err(error) = service::restart_nonblocking().await {
                        tracing::error!(error = %error, "Could not restart linebreak.service after remote update");
                        gateway_handle
                            .update_in_progress
                            .store(false, Ordering::SeqCst);
                    }
                }
                "exec" => {
                    if let Ok(mut slot) = gateway_handle.reexec.lock() {
                        *slot = Some(target_exe);
                    }
                    let _ = gateway_handle.shutdown.send(true);
                }
                _ => {
                    gateway_handle
                        .update_in_progress
                        .store(false, Ordering::SeqCst);
                }
            }
        });
    }

    (
        HttpStatus::OK,
        Json(json!({
            "updated": true,
            "from": CURRENT,
            "to": latest.to_string(),
            "restarting": restarting,
            "restartMode": restart_mode,
            "pid": std::process::id(),
        })),
    )
        .into_response()
}

pub fn routes() -> Router<Gateway> {
    Router::new().route("/api/update", get(status_handler).post(apply_handler))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_and_compares_release_versions() {
        let version = |version| release_version(version).unwrap();
        assert!(version("v0.1.10").cmp_precedence(&version("0.1.2")).is_gt());
        assert!(
            version("v1.0.0")
                .cmp_precedence(&version("1.0.0-rc.2"))
                .is_gt()
        );
        assert!(
            version("v1.0.0+release")
                .cmp_precedence(&version("1.0.0+local"))
                .is_eq()
        );
        assert!(release_version("latest").is_err());
    }

    #[test]
    fn uses_linux_release_asset_names() {
        assert_eq!(
            archive_name("x86_64").unwrap(),
            "linebreak-linux-x86_64.tar.gz"
        );
        assert_eq!(
            archive_name("aarch64").unwrap(),
            "linebreak-linux-aarch64.tar.gz"
        );
        assert!(archive_name("riscv64").is_err());
    }

    #[test]
    fn verifies_checksums_and_rejects_mismatches() {
        let asset = archive_name("x86_64").unwrap();
        let hex = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        let expected = parse_checksum(format!("{hex}  {asset}\n").as_bytes(), asset).unwrap();
        assert!(verify_checksum(expected, Sha256::digest(b"abc").into()).is_ok());
        assert!(verify_checksum(expected, Sha256::digest(b"changed").into()).is_err());
        assert!(parse_checksum(format!("{hex}  another.tar.gz\n").as_bytes(), asset).is_err());
        assert!(parse_checksum(format!("invalid  {asset}\n").as_bytes(), asset).is_err());
        assert!(parse_checksum(format!("{hex} *{asset}\r\n").as_bytes(), asset).is_ok());
    }

    #[tokio::test]
    async fn staged_binary_must_report_the_expected_version_before_replacement() {
        use flate2::{Compression, write::GzEncoder};
        use std::{fs, os::unix::fs::MetadataExt};

        let directory = tempfile::tempdir().unwrap();
        let target = directory.path().join("linebreak");
        fs::write(&target, b"old binary").unwrap();
        let old_inode = fs::metadata(&target).unwrap().ino();

        let candidate = b"#!/bin/sh\n[ \"$1:$2\" = version:--json ] || exit 1\nprintf '%s\\n' '{\"version\":\"1.2.3\"}'\n";
        let mut tar = tar::Builder::new(GzEncoder::new(
            tempfile::tempfile().unwrap(),
            Compression::default(),
        ));
        let mut header = tar::Header::new_gnu();
        header.set_size(candidate.len() as u64);
        header.set_mode(0o755);
        tar.append_data(&mut header, "linebreak", &candidate[..])
            .unwrap();
        let mut archive = tar.into_inner().unwrap().finish().unwrap();

        let stage = || NamedTempFile::new_in(directory.path()).unwrap();
        assert!(
            install_archive(&mut archive, stage(), &target, &Version::new(1, 2, 4))
                .await
                .is_err()
        );
        assert_eq!(fs::read(&target).unwrap(), b"old binary");
        assert_eq!(directory.path().read_dir().unwrap().count(), 1);

        install_archive(&mut archive, stage(), &target, &Version::new(1, 2, 3))
            .await
            .unwrap();
        let metadata = fs::metadata(&target).unwrap();
        assert_ne!(metadata.ino(), old_inode);
        assert_eq!(metadata.permissions().mode() & 0o777, 0o755);
        assert_eq!(fs::read(&target).unwrap(), candidate);
    }

    #[test]
    fn update_check_cache_respects_ttl_and_permissions() {
        use std::os::unix::fs::MetadataExt;

        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("update-check.json");
        let latest = Version::new(0, 9, 0);
        write_cache(&path, 1_000, &latest);

        assert_eq!(fs::metadata(&path).unwrap().mode() & 0o777, 0o600);
        assert_eq!(read_fresh_cache(&path, 1_000), Some(latest.clone()));
        assert_eq!(
            read_fresh_cache(&path, 1_000 + UPDATE_CHECK_TTL_SECS - 1),
            Some(latest)
        );
        assert_eq!(read_fresh_cache(&path, 1_000 + UPDATE_CHECK_TTL_SECS), None);
        assert_eq!(read_fresh_cache(&path, 999), None);

        fs::write(&path, "not json").unwrap();
        assert_eq!(read_fresh_cache(&path, 1_000), None);
    }

    #[test]
    fn update_notice_compares_versions_and_env_opt_out() {
        let current = Version::new(0, 1, 2);
        let newer = notice_for_versions(&current, &Version::new(0, 1, 3)).unwrap();
        assert!(newer.message().contains("linebreak update"));
        assert!(newer.message().contains("v0.1.3"));
        assert!(notice_for_versions(&current, &current).is_none());
        assert!(notice_for_versions(&current, &Version::new(0, 1, 1)).is_none());

        assert!(disabled_by_env_value(Some(OsStr::new("1"))));
        assert!(disabled_by_env_value(Some(OsStr::new("true"))));
        assert!(disabled_by_env_value(Some(OsStr::new("yes"))));
        assert!(!disabled_by_env_value(None));
        assert!(!disabled_by_env_value(Some(OsStr::new(""))));
        assert!(!disabled_by_env_value(Some(OsStr::new("0"))));
        assert!(!disabled_by_env_value(Some(OsStr::new("false"))));
    }
}
