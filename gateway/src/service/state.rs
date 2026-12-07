use crate::tui::{Tone, indicator};
use anyhow::{Context, Result};
use serde::Serialize;
use std::{
    collections::BTreeMap,
    time::{Duration, SystemTime, UNIX_EPOCH},
};

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct State {
    pub load_state: String,
    pub active_state: String,
    pub sub_state: String,
    pub unit_file_state: String,
    pub pid: Option<u32>,
    pub entered_at: Option<u64>,
    pub memory_bytes: Option<u64>,
    pub tasks: Option<u64>,
    pub restarts: Option<u64>,
    pub exit_status: Option<i32>,
    pub result: String,
    pub unit_path: String,
    #[serde(skip)]
    pub start_timeout: Option<Duration>,
    #[serde(skip)]
    pub restart_delay: Option<Duration>,
}

pub const PROPERTIES: &[&str] = &[
    "LoadState",
    "ActiveState",
    "SubState",
    "UnitFileState",
    "MainPID",
    "ActiveEnterTimestamp",
    "MemoryCurrent",
    "TasksCurrent",
    "NRestarts",
    "ExecMainStatus",
    "Result",
    "FragmentPath",
    "TimeoutStartUSec",
    "RestartUSec",
];

impl State {
    pub fn parse(text: &str) -> Result<Self> {
        let properties: BTreeMap<_, _> = text
            .lines()
            .filter_map(|line| line.split_once('='))
            .collect();
        let get = |key| properties.get(key).copied().unwrap_or_default();
        let number = |key| get(key).parse::<u64>().ok().filter(|&n| n != u64::MAX);
        Ok(Self {
            load_state: properties
                .get("LoadState")
                .context("systemctl did not report LoadState")?
                .to_string(),
            active_state: properties
                .get("ActiveState")
                .context("systemctl did not report ActiveState")?
                .to_string(),
            sub_state: get("SubState").into(),
            unit_file_state: get("UnitFileState").into(),
            pid: get("MainPID").parse().ok().filter(|&pid| pid != 0),
            entered_at: get("ActiveEnterTimestamp")
                .strip_prefix('@')
                .and_then(|seconds| seconds.parse().ok()),
            memory_bytes: number("MemoryCurrent"),
            tasks: number("TasksCurrent"),
            restarts: number("NRestarts"),
            exit_status: get("ExecMainStatus").parse().ok(),
            result: get("Result").into(),
            unit_path: get("FragmentPath").into(),
            start_timeout: duration(get("TimeoutStartUSec")),
            restart_delay: duration(get("RestartUSec")),
        })
    }

    pub fn exit_code(&self) -> u8 {
        if self.load_state == "not-found" {
            return 4;
        }
        match self.active_state.as_str() {
            "active" | "reloading" => 0,
            "failed" => 1,
            _ => 3,
        }
    }

    pub fn status(&self) -> (String, Tone) {
        let (label, tone) = match self.active_state.as_str() {
            "active" => ("Running", Tone::Green),
            "reloading" => ("Reloading", Tone::Amber),
            "activating" => ("Starting", Tone::Amber),
            "deactivating" => ("Stopping", Tone::Amber),
            "failed" => ("Failed", Tone::Red),
            "inactive" => ("Inactive", Tone::Dim),
            _ => ("Unknown", Tone::Dim),
        };
        let mut label = format!("{} {label}", indicator(tone));
        if self.active_state == "failed" {
            if let Some(code) = self.exit_status {
                label.push_str(&format!(" (exit {code})"));
            }
            if !self.result.is_empty() {
                label.push_str(&format!(" · {}", crate::tui::clean(&self.result)));
            }
        }
        (label, tone)
    }

    pub fn uptime(&self, now: SystemTime) -> Option<String> {
        if self.exit_code() != 0 {
            return None;
        }
        let now = now.duration_since(UNIX_EPOCH).ok()?.as_secs();
        let elapsed = now.saturating_sub(self.entered_at?);
        let parts = [
            (elapsed / 86400, 'd'),
            (elapsed / 3600 % 24, 'h'),
            (elapsed / 60 % 60, 'm'),
            (elapsed % 60, 's'),
        ];
        let first = parts
            .iter()
            .position(|&(n, _)| n != 0)
            .unwrap_or(parts.len() - 1);
        Some(
            parts[first..]
                .iter()
                .map(|(n, unit)| format!("{n}{unit}"))
                .collect::<Vec<_>>()
                .join(" "),
        )
    }
}

fn duration(text: &str) -> Option<Duration> {
    if text.is_empty() || text == "infinity" {
        return None;
    }
    let mut seconds = 0.0;
    for part in text.split_ascii_whitespace() {
        let index = part.find(|c: char| !c.is_ascii_digit() && c != '.')?;
        let (number, unit) = part.split_at(index);
        let scale = match unit {
            "w" => 604800.0,
            "d" => 86400.0,
            "h" => 3600.0,
            "min" => 60.0,
            "s" => 1.0,
            "ms" => 1e-3,
            "us" | "μs" => 1e-6,
            _ => return None,
        };
        seconds += number.parse::<f64>().ok()? * scale;
    }
    Duration::try_from_secs_f64(seconds).ok()
}

pub fn memory(bytes: u64) -> String {
    const UNITS: &[&str] = &["B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB"];
    let mut value = bytes as f64;
    let mut units = UNITS.iter();
    let mut unit = units.next().unwrap();
    for next in units {
        if value < 1024.0 {
            break;
        }
        value /= 1024.0;
        unit = next;
    }
    if unit == &"B" {
        format!("{bytes} B")
    } else {
        format!("{value:.1} {unit}")
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn parses_systemd_status_fixtures() {
        let active = State::parse(concat!(
            "LoadState=loaded\nActiveState=active\nSubState=running\nUnitFileState=enabled\n",
            "MainPID=42\nActiveEnterTimestamp=@1000\nMemoryCurrent=1572864\nTasksCurrent=7\n",
            "NRestarts=2\nExecMainStatus=0\nResult=success\nFragmentPath=/home/a=b/unit\n",
            "TimeoutStartUSec=1min 30s\nRestartUSec=2s 25ms\n",
        ))
        .unwrap();
        assert_eq!(active.exit_code(), 0);
        assert_eq!(active.pid, Some(42));
        assert_eq!(active.tasks, Some(7));
        assert_eq!(active.restarts, Some(2));
        assert_eq!(active.unit_path, "/home/a=b/unit");
        assert_eq!(
            active
                .uptime(UNIX_EPOCH + Duration::from_secs(4723))
                .as_deref(),
            Some("1h 2m 3s")
        );
        assert_eq!(memory(active.memory_bytes.unwrap()), "1.5 MiB");
        assert_eq!(memory(192), "192 B");
        assert_eq!(memory(2 << 30), "2.0 GiB");
        assert_eq!(active.start_timeout, Some(Duration::from_secs(90)));
        assert_eq!(active.restart_delay, Some(Duration::from_millis(2025)));

        let inactive = State::parse(
            "LoadState=loaded\nActiveState=inactive\nMainPID=0\nMemoryCurrent=[not set]\n",
        )
        .unwrap();
        assert_eq!(inactive.exit_code(), 3);
        assert_eq!(inactive.status().0, "○ Inactive");
        assert_eq!(inactive.pid, None);
        assert_eq!(inactive.memory_bytes, None);
        assert_eq!(inactive.uptime(UNIX_EPOCH), None);

        let failed = State::parse("LoadState=loaded\nActiveState=failed\nSubState=failed\nResult=exit-code\nExecMainStatus=78\n").unwrap();
        assert_eq!(failed.exit_code(), 1);
        assert_eq!(failed.status().0, "✕ Failed (exit 78) · exit-code");
        assert!(State::parse("Permission denied").is_err());
    }
}
