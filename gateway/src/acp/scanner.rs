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

/// Built-in read-only local session discovery fallback for harnesses whose ACP
/// bridge may not expose `session/list`.
pub fn has_local_sessions(e: &Entry) -> bool {
    matches!(e.id.as_str(), "deepseek" | "muse") && !e.roots.is_empty()
}

pub fn local_sessions(e: &Entry) -> Vec<Record> {
    let Some(home) = std::env::var_os("HOME").map(PathBuf::from) else {
        return vec![];
    };
    match e.id.as_str() {
        "deepseek" => {
            let dsh_home = std::env::var_os("DSH_HOME")
                .filter(|s| !s.is_empty())
                .map(PathBuf::from)
                .unwrap_or_else(|| home.join(".dsh"));
            scan_deepseek_sessions(e, &dsh_home)
        }
        "muse" => {
            let dirs = super::workspace::muse::resolve_muse_dirs(&home);
            scan_muse_sessions(e, &dirs)
        }
        _ => vec![],
    }
}

fn scan_deepseek_sessions(e: &Entry, dsh_home: &Path) -> Vec<Record> {
    let mut roots = vec![dsh_home.join("sessions")];
    if let Ok(entries) = std::fs::read_dir(dsh_home.join("profiles")) {
        for entry in entries.flatten() {
            if entry.file_type().is_ok_and(|k| k.is_dir()) {
                roots.push(entry.path().join("sessions"));
            }
        }
    }
    scan_session_dirs(e, &roots)
}

fn scan_muse_sessions(e: &Entry, muse_dirs: &[PathBuf]) -> Vec<Record> {
    let roots: Vec<PathBuf> = muse_dirs.iter().map(|d| d.join("sessions")).collect();
    scan_session_dirs(e, &roots)
}

fn scan_session_dirs(e: &Entry, roots: &[PathBuf]) -> Vec<Record> {
    use rustix::fs::{CWD, Mode, OFlags, ResolveFlags, openat2};
    use std::collections::HashSet;

    let mut records = vec![];
    let mut seen = HashSet::new();
    for root in roots {
        let Ok(root) = root.canonicalize() else {
            continue;
        };
        if !root.is_dir() {
            continue;
        }
        let mut todo = vec![root];
        while let Some(dir) = todo.pop() {
            let Ok(items) = std::fs::read_dir(dir) else {
                continue;
            };
            for item in items.flatten() {
                let Ok(kind) = item.file_type() else {
                    continue;
                };
                if kind.is_dir() {
                    todo.push(item.path());
                    continue;
                }
                if !kind.is_file() {
                    continue;
                }
                let path = item.path();
                let ext = path.extension().and_then(|s| s.to_str());
                if !matches!(ext, Some("json" | "jsonl")) {
                    continue;
                }
                let Ok(fd) = openat2(
                    CWD,
                    &path,
                    OFlags::RDONLY | OFlags::NONBLOCK | OFlags::CLOEXEC,
                    Mode::empty(),
                    ResolveFlags::NO_SYMLINKS,
                ) else {
                    continue;
                };
                let file = std::fs::File::from(fd);
                if !file.metadata().is_ok_and(|m| m.is_file()) {
                    continue;
                }
                let fallback_id = fallback_session_id(&path);
                let parsed = if ext == Some("jsonl") {
                    parse_jsonl_session(BufReader::new(file), fallback_id.as_deref())
                } else {
                    parse_json_session(BufReader::new(file), fallback_id.as_deref())
                };
                if let Some(record) = parsed
                    && e.directory(&record.cwd).is_some()
                    && seen.insert(record.native.clone())
                {
                    records.push(record);
                }
            }
        }
    }
    records
}

fn fallback_session_id(path: &Path) -> Option<String> {
    let stem = path.file_stem()?.to_str()?;
    if stem == "session" || stem == "events" || stem == "history" {
        return path
            .parent()
            .and_then(|p| p.file_name())
            .and_then(|s| s.to_str())
            .filter(|s| !s.is_empty() && *s != "sessions")
            .map(str::to_owned);
    }
    (!stem.is_empty()).then(|| stem.to_owned())
}

fn timestamp_ms(v: &Value) -> Option<i64> {
    v.as_i64().or_else(|| {
        chrono::DateTime::parse_from_rfc3339(v.as_str()?)
            .ok()
            .map(|t| t.timestamp_millis())
    })
}

fn extract_text(v: &Value) -> Option<String> {
    if let Some(s) = v.as_str() {
        return (!s.trim().is_empty()).then(|| s.to_owned());
    }
    if let Some(arr) = v.as_array() {
        let joined: String = arr
            .iter()
            .filter_map(|part| part["text"].as_str().or_else(|| part.as_str()))
            .collect::<Vec<_>>()
            .join("\n");
        return (!joined.trim().is_empty()).then_some(joined);
    }
    v["text"]
        .as_str()
        .filter(|s| !s.trim().is_empty())
        .map(str::to_owned)
}

fn record_message_updates(v: &Value, counter: &mut usize, updates: &mut Vec<Value>) {
    let role = v["role"]
        .as_str()
        .or_else(|| v["payload"]["role"].as_str())
        .or_else(|| v["message"]["role"].as_str());
    let kind = match role {
        Some("user") => "user_message_chunk",
        Some("assistant" | "agent") => "agent_message_chunk",
        _ => return,
    };
    let text = extract_text(&v["content"])
        .or_else(|| extract_text(&v["text"]))
        .or_else(|| extract_text(&v["payload"]["content"]))
        .or_else(|| extract_text(&v["message"]["content"]));
    let Some(text) = text else { return };
    *counter += 1;
    let fallback = format!("local-{counter}");
    let mid = v["id"]
        .as_str()
        .or_else(|| v["messageId"].as_str())
        .unwrap_or(&fallback);
    updates.push(serde_json::json!({
        "sessionUpdate": kind,
        "messageId": mid,
        "content": {"type": "text", "text": text},
    }));
}

fn parse_json_session(reader: impl BufRead, fallback_id: Option<&str>) -> Option<Record> {
    let v: Value = serde_json::from_reader(reader).ok()?;
    let id = v["sessionId"]
        .as_str()
        .or_else(|| v["session_id"].as_str())
        .or_else(|| v["id"].as_str())
        .or(fallback_id)?
        .trim();
    if id.is_empty() {
        return None;
    }
    let cwd = v["cwd"]
        .as_str()
        .or_else(|| v["workingDirectory"].as_str())
        .or_else(|| v["working_directory"].as_str())?;
    if !Path::new(cwd).is_absolute() {
        return None;
    }
    let title = v["title"]
        .as_str()
        .or_else(|| v["name"].as_str())
        .map(str::to_owned);
    let updated = timestamp_ms(&v["updatedAt"])
        .or_else(|| timestamp_ms(&v["updated_at"]))
        .or_else(|| timestamp_ms(&v["createdAt"]))
        .or_else(|| timestamp_ms(&v["timestamp"]));
    let parent = v["parentSessionId"]
        .as_str()
        .or_else(|| v["parent_session_id"].as_str())
        .map(str::to_owned);
    let mut updates = vec![];
    let mut counter = 0;
    if let Some(messages) = v["messages"].as_array() {
        for msg in messages {
            record_message_updates(msg, &mut counter, &mut updates);
        }
    }
    Some(Record {
        native: id.into(),
        cwd: cwd.into(),
        title,
        updated,
        parent,
        transcript: (!updates.is_empty()).then(|| history::replay(&updates)),
    })
}

fn parse_jsonl_session(mut reader: impl BufRead, fallback_id: Option<&str>) -> Option<Record> {
    let mut native: Option<String> = None;
    let mut cwd: Option<String> = None;
    let mut title: Option<String> = None;
    let mut updated: Option<i64> = None;
    let mut parent: Option<String> = None;
    let mut updates = vec![];
    let mut counter = 0;
    let mut line = String::new();
    while reader.read_line(&mut line).ok()? != 0 {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            line.clear();
            continue;
        }
        let Ok(v) = serde_json::from_str::<Value>(trimmed) else {
            if !line.ends_with('\n') {
                break;
            }
            line.clear();
            continue;
        };
        line.clear();
        let meta = if v["payload"].is_object() {
            &v["payload"]
        } else {
            &v
        };
        if native.is_none() {
            native = meta["sessionId"]
                .as_str()
                .or_else(|| meta["session_id"].as_str())
                .or_else(|| v["sessionId"].as_str())
                .or_else(|| v["session_id"].as_str())
                .or_else(|| {
                    matches!(
                        v["type"].as_str(),
                        Some("session" | "session_meta" | "session.created" | "meta")
                    )
                    .then(|| meta["id"].as_str())
                    .flatten()
                })
                .filter(|s| !s.trim().is_empty())
                .map(str::to_owned);
        }
        if cwd.is_none() {
            cwd = meta["cwd"]
                .as_str()
                .or_else(|| meta["workingDirectory"].as_str())
                .or_else(|| meta["working_directory"].as_str())
                .or_else(|| v["cwd"].as_str())
                .filter(|p| Path::new(p).is_absolute())
                .map(str::to_owned);
        }
        if title.is_none() {
            title = meta["title"]
                .as_str()
                .or_else(|| v["title"].as_str())
                .filter(|s| !s.trim().is_empty())
                .map(str::to_owned);
        }
        if parent.is_none() {
            parent = meta["parentSessionId"]
                .as_str()
                .or_else(|| meta["parent_session_id"].as_str())
                .map(str::to_owned);
        }
        if let Some(ts) = timestamp_ms(&v["updatedAt"])
            .or_else(|| timestamp_ms(&v["updated_at"]))
            .or_else(|| timestamp_ms(&v["timestamp"]))
            .or_else(|| timestamp_ms(&meta["updatedAt"]))
        {
            updated = Some(updated.map_or(ts, |prev| prev.max(ts)));
        }
        record_message_updates(&v, &mut counter, &mut updates);
    }
    let native = native.or_else(|| fallback_id.map(str::to_owned))?;
    let cwd = cwd?;
    Some(Record {
        native,
        cwd,
        title,
        updated,
        parent,
        transcript: (!updates.is_empty()).then(|| history::replay(&updates)),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[test]
    fn scans_deepseek_and_muse_local_sessions_within_workspace_roots() {
        let tmp = tempfile::tempdir().unwrap();
        let allowed = tmp.path().join("allowed");
        let outside = tmp.path().join("outside");
        fs::create_dir_all(&allowed).unwrap();
        fs::create_dir_all(&outside).unwrap();
        let allowed_canon = allowed.canonicalize().unwrap();
        let outside_canon = outside.canonicalize().unwrap();

        // DeepSeek JSON session inside allowed root + one outside root.
        let dsh_home = tmp.path().join("dsh");
        fs::create_dir_all(dsh_home.join("sessions")).unwrap();
        fs::write(
            dsh_home.join("sessions/ds-1.json"),
            serde_json::json!({
                "id": "ds-1",
                "cwd": allowed_canon,
                "title": "Fix parser",
                "updatedAt": 1_700_000_000_000_i64,
                "messages": [
                    {"id": "m1", "role": "user", "content": "Please fix parser"},
                    {"id": "m2", "role": "assistant", "content": "Done"}
                ]
            })
            .to_string(),
        )
        .unwrap();
        fs::write(
            dsh_home.join("sessions/ds-outside.json"),
            serde_json::json!({
                "id": "ds-outside",
                "cwd": outside_canon,
                "title": "Secret"
            })
            .to_string(),
        )
        .unwrap();

        let ds_entry = Entry {
            host: None,
            id: "deepseek".into(),
            name: "DeepSeek".into(),
            icon: None,
            order: None,
            roots: vec![allowed_canon.clone()],
            skill_dirs: vec![],
        };
        let ds_records = scan_deepseek_sessions(&ds_entry, &dsh_home);
        assert_eq!(ds_records.len(), 1);
        assert_eq!(ds_records[0].native, "ds-1");
        assert_eq!(ds_records[0].title.as_deref(), Some("Fix parser"));
        assert!(
            ds_records[0]
                .transcript
                .as_ref()
                .is_some_and(|t| !t.is_empty())
        );

        // Muse JSONL session inside allowed root + one outside root.
        let muse_home = tmp.path().join("muse");
        fs::create_dir_all(muse_home.join("sessions/muse-42")).unwrap();
        fs::write(
            muse_home.join("sessions/muse-42/session.jsonl"),
            format!(
                "{}\n{}\n{}\n",
                serde_json::json!({
                    "type": "session_meta",
                    "timestamp": "2026-12-01T12:00:00Z",
                    "payload": {"id": "muse-42", "cwd": allowed_canon, "title": "Refactor auth"}
                }),
                serde_json::json!({"role": "user", "content": "Audit auth"}),
                serde_json::json!({"role": "assistant", "content": "Looks good"}),
            ),
        )
        .unwrap();
        fs::create_dir_all(muse_home.join("sessions/muse-out")).unwrap();
        fs::write(
            muse_home.join("sessions/muse-out/session.jsonl"),
            format!(
                "{}\n",
                serde_json::json!({
                    "type": "session_meta",
                    "payload": {"id": "muse-out", "cwd": outside_canon}
                })
            ),
        )
        .unwrap();

        let muse_entry = Entry {
            host: None,
            id: "muse".into(),
            name: "Muse".into(),
            icon: None,
            order: None,
            roots: vec![allowed_canon],
            skill_dirs: vec![],
        };
        let muse_records = scan_muse_sessions(&muse_entry, &[muse_home]);
        assert_eq!(muse_records.len(), 1);
        assert_eq!(muse_records[0].native, "muse-42");
        assert_eq!(muse_records[0].title.as_deref(), Some("Refactor auth"));
        assert!(
            muse_records[0]
                .transcript
                .as_ref()
                .is_some_and(|t| !t.is_empty())
        );
    }
}
