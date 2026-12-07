//! Operator-selected, read-only adapters. Both the source and every reported cwd
//! must resolve under this harness's allowed roots, including through symlinks.
use super::{history, projection::Message};
use crate::{config::Entry, store::*};
use serde::Deserialize;
use serde_json::Value;
use std::{
    io::{BufRead, BufReader},
    path::{Path, PathBuf},
};

#[derive(Clone, Deserialize)]
#[serde(tag = "format", rename_all = "snake_case")]
pub enum Source {
    JsonIndex { path: PathBuf },
    CodexRollout { path: PathBuf },
}
pub struct Record {
    pub native: String,
    pub cwd: String,
    pub title: Option<String>,
    pub updated: Option<i64>,
    pub parent: Option<String>,
    pub transcript: Option<Vec<Message>>,
}
impl Record {
    pub fn from(v: &Value) -> Option<Self> {
        Some(Self {
            native: v["sessionId"].as_str()?.into(),
            cwd: v["cwd"].as_str()?.into(),
            title: v["title"].as_str().map(str::to_owned),
            updated: v["updatedAt"].as_i64().or_else(|| {
                chrono::DateTime::parse_from_rfc3339(v["updatedAt"].as_str()?)
                    .ok()
                    .map(|t| t.timestamp_millis())
            }),
            parent: v["parentSessionId"].as_str().map(str::to_owned),
            transcript: None,
        })
    }
}
impl Source {
    pub fn scan(&self, e: &Entry) -> Api<Vec<Record>> {
        let path = match self {
            Self::JsonIndex { path } | Self::CodexRollout { path } => path,
        };
        let mut records = vec![];
        for root in &e.roots {
            let Ok(path) = root.join(path).canonicalize() else {
                continue;
            };
            if !path.starts_with(root) {
                continue;
            }
            match self {
                Self::JsonIndex { .. } => {
                    if !path.is_file() {
                        continue;
                    }
                    let file = std::fs::File::open(&path).map_err(|_| super::UNAVAILABLE)?;
                    let index: Vec<Value> = serde_json::from_reader(file)?;
                    for v in index {
                        if let Some(mut r) = Record::from(&v) {
                            r.transcript = v["updates"].as_array().map(|u| history::replay(u));
                            records.push(r);
                        }
                    }
                }
                Self::CodexRollout { .. } => {
                    // Codex partitions its rollout files into dated directories.
                    let mut todo = vec![path];
                    while let Some(candidate) = todo.pop() {
                        let Ok(p) = candidate.canonicalize() else {
                            continue;
                        };
                        if !p.starts_with(root) {
                            continue;
                        }
                        if p.is_dir() {
                            for item in std::fs::read_dir(&p)
                                .map_err(|_| super::UNAVAILABLE)?
                                .flatten()
                            {
                                if let Ok(ty) = item.file_type()
                                    && (ty.is_dir()
                                        || (ty.is_file()
                                            && item
                                                .file_name()
                                                .to_string_lossy()
                                                .starts_with("rollout-")
                                            && item
                                                .path()
                                                .extension()
                                                .is_some_and(|ext| ext == "jsonl")))
                                {
                                    todo.push(item.path());
                                }
                            }
                        } else if p.is_file()
                            && let Ok(file) = std::fs::File::open(p)
                            && let Some(r) = rollout(BufReader::new(file))
                        {
                            records.push(r);
                        }
                    }
                }
            }
        }
        Ok(records)
    }
}
/// A live Codex client can hold the native writer lock. Read the one native
/// rollout named by ACP from the local Codex data directory in that case.
pub fn busy_codex_history(e: &Entry, native: &str, cwd: &str) -> Option<Vec<Message>> {
    use rustix::fs::{CWD, Mode, OFlags, ResolveFlags, openat2};
    uuid::Uuid::parse_str(native).ok()?;
    let home = std::env::var_os("CODEX_HOME")
        .map(PathBuf::from)
        .or_else(|| std::env::var_os("HOME").map(|home| PathBuf::from(home).join(".codex")))?;
    let root = home.join("sessions").canonicalize().ok()?;
    let suffix = format!("-{native}.jsonl");
    let mut directories = vec![root];
    while let Some(dir) = directories.pop() {
        let Ok(items) = std::fs::read_dir(dir) else {
            continue;
        };
        for item in items.flatten() {
            let Ok(kind) = item.file_type() else {
                continue;
            };
            if kind.is_dir() {
                directories.push(item.path());
            } else if kind.is_file()
                && item
                    .file_name()
                    .to_str()
                    .is_some_and(|name| name.starts_with("rollout-") && name.ends_with(&suffix))
            {
                let Ok(fd) = openat2(
                    CWD,
                    item.path(),
                    OFlags::RDONLY | OFlags::NONBLOCK | OFlags::CLOEXEC,
                    Mode::empty(),
                    ResolveFlags::NO_SYMLINKS,
                ) else {
                    continue;
                };
                let file = std::fs::File::from(fd);
                if file.metadata().is_ok_and(|meta| meta.is_file())
                    && let Some(record) = rollout(BufReader::new(file))
                    && record.native == native
                    && e.directory(&record.cwd) == e.directory(cwd)
                    && e.directory(cwd).is_some()
                {
                    return record.transcript;
                }
            }
        }
    }
    None
}
fn rollout(mut reader: impl BufRead) -> Option<Record> {
    let mut meta = None;
    let mut updates = vec![];
    let mut line = String::new();
    let mut message = 0;
    while reader.read_line(&mut line).ok()? != 0 {
        let Ok(v) = serde_json::from_str::<Value>(&line) else {
            if !line.ends_with('\n') {
                break;
            }
            return None;
        };
        line.clear();
        let p = &v["payload"];
        match v["type"].as_str() {
            Some("session_meta") => {
                let cwd = p["cwd"].as_str()?;
                if !Path::new(cwd).is_absolute() {
                    return None;
                }
                meta = Record::from(
                    &serde_json::json!({"sessionId":p["id"],"cwd":cwd,"updatedAt":v["timestamp"]}),
                );
            }
            Some("response_item") if p["type"] == "message" => {
                let kind = match p["role"].as_str() {
                    Some("user") => "user_message_chunk",
                    Some("assistant") => "agent_message_chunk",
                    _ => continue,
                };
                message += 1;
                let local_id = format!("rollout-{message}");
                let mid = p["id"].as_str().unwrap_or(&local_id);
                for block in p["content"].as_array()? {
                    if let Some(s) = block["text"].as_str() {
                        updates.push(serde_json::json!({"sessionUpdate":kind,"messageId":mid,"content":{"type":"text","text":s}}));
                    }
                }
            }
            _ => (),
        }
    }
    let mut r = meta?;
    r.transcript = Some(history::replay(&updates));
    Some(r)
}
