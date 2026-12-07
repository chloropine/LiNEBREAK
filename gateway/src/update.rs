use crate::{
    service,
    tui::{self, Output, Tone},
};
use anyhow::{Context, Result, ensure};
use clap::Args;
use flate2::read::GzDecoder;
use reqwest::{Client, RequestBuilder, Response, StatusCode, header::ACCEPT};
use semver::Version;
use serde::Deserialize;
use serde_json::json;
use sha2::{Digest, Sha256};
use std::{
    env,
    fs::{File, Permissions},
    io::{self, IsTerminal, Seek, Write},
    os::unix::fs::PermissionsExt,
    path::{Path, PathBuf},
    time::Instant,
};
use tempfile::NamedTempFile;
use unicode_width::UnicodeWidthStr;

const API: &str = "https://api.github.com/repos/chloropine/LiNEBREAK/releases";
const DOWNLOADS: &str = "https://github.com/chloropine/LiNEBREAK/releases/download";
const CURRENT: &str = env!("CARGO_PKG_VERSION");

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

async fn send(request: RequestBuilder) -> reqwest::Result<Response> {
    // Redirects to GitHub's asset CDN can contain signed query parameters.
    request.send().await.map_err(reqwest::Error::without_url)
}

fn successful(response: &Response, label: &str) -> Result<()> {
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
}
