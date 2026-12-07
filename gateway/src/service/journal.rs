use super::UNIT;
use crate::tui::{self, Output, Tone};
use anyhow::{Context, Result, bail};
use chrono::{DateTime, SecondsFormat};
use serde::Serialize;
use serde_json::Value;
use std::{io::Write, process::Stdio};
use tokio::{
    io::{AsyncBufReadExt, BufReader, Lines},
    process::{Child, ChildStdout, Command},
};

#[derive(Serialize)]
pub struct Entry {
    timestamp: Option<String>,
    level: &'static str,
    message: String,
}

impl Entry {
    fn parse(raw: &str) -> Option<Self> {
        let fields: Value = serde_json::from_str(raw).ok()?;
        let timestamp = fields["__REALTIME_TIMESTAMP"]
            .as_str()
            .and_then(|s| s.parse().ok())
            .and_then(DateTime::from_timestamp_micros)
            .map(|ts| ts.to_rfc3339_opts(SecondsFormat::AutoSi, true));
        let level = match fields["PRIORITY"].as_str() {
            Some("0" | "1" | "2" | "3") => "ERROR",
            Some("4") => "WARN",
            Some("5" | "6") => "INFO",
            Some("7") => "DEBUG",
            _ => "LOG",
        };
        let message = match &fields["MESSAGE"] {
            Value::String(message) => message.clone(),
            Value::Array(bytes) => {
                let bytes: Vec<u8> = bytes
                    .iter()
                    .map(|n| u8::try_from(n.as_u64()?).ok())
                    .collect::<Option<_>>()?;
                String::from_utf8_lossy(&bytes).into_owned()
            }
            _ => return None,
        };
        Some(Self {
            timestamp,
            level,
            message,
        })
    }

    fn tone(&self) -> Tone {
        match self.level {
            "ERROR" => Tone::Red,
            "WARN" => Tone::Amber,
            "INFO" => Tone::Green,
            _ => Tone::Dim,
        }
    }

    pub fn text(&self) -> String {
        format!(
            "{} {} {}",
            self.time(),
            self.level,
            tui::clean(&self.message)
        )
    }

    fn time(&self) -> &str {
        self.timestamp.as_deref().unwrap_or("—")
    }
}

fn open(
    lines: Option<usize>,
    follow: bool,
    errors: bool,
) -> Result<(Child, Lines<BufReader<ChildStdout>>)> {
    let mut journal = Command::new("journalctl");
    journal.args(["--user", "-u", UNIT, "--no-pager", "--output=json"]);
    if let Some(lines) = lines {
        journal.arg(format!("--lines={lines}"));
    }
    if follow {
        journal.arg("--follow");
    }
    if errors {
        journal.arg("--priority=err");
    }
    let mut child = journal
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true)
        .spawn()
        .context("could not run journalctl --user")?;
    let pipe = child.stdout.take().context("missing journal output pipe")?;
    Ok((child, BufReader::new(pipe).lines()))
}

pub async fn recent_errors() -> Result<Vec<Entry>> {
    // The failed-service summary keeps the last five errors.
    let (mut child, mut lines) = open(Some(5), false, true)?;
    let mut entries = Vec::new();
    while let Some(line) = lines.next_line().await? {
        entries.extend(Entry::parse(&line));
    }
    if !child.wait().await?.success() {
        bail!("could not read recent errors from the user journal");
    }
    Ok(entries)
}

pub async fn show(lines: Option<usize>, follow: bool, out: &Output) -> Result<u8> {
    let (mut child, mut lines) = open(lines, follow, false)?;
    let mut count = 0;
    while let Some(line) = lines.next_line().await? {
        let Some(entry) = Entry::parse(&line) else {
            continue;
        };
        count += 1;
        if out.json {
            out.json_line(&entry)?;
        } else {
            let time = out.paint(Tone::Cyan, entry.time());
            let level = out.paint(entry.tone(), entry.level);
            writeln!(
                std::io::stdout().lock(),
                "{time} {level} {}",
                tui::clean(&entry.message)
            )?;
        }
    }
    let status = child.wait().await?;
    if !status.success() {
        bail!("journalctl could not read the LiNEBREAK user journal ({status})");
    }
    if count == 0 && !out.json {
        writeln!(std::io::stdout().lock(), "No LiNEBREAK user service logs.")?;
    }
    Ok(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn parses_priority_timestamp_and_message() {
        let log = Entry::parse(r#"{"__REALTIME_TIMESTAMP":"1234567890000000","PRIORITY":"3","MESSAGE":[102,97,105,108]}"#).unwrap();
        assert_eq!(log.text(), "2009-02-13T23:31:30Z ERROR fail");
    }
}
