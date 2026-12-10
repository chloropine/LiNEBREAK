use super::{
    attachments::restore_codex_replay_images,
    projection::{Message, Projection},
    scanner::Record,
};
use crate::{config::Entry, store::*};
use rusqlite::{OptionalExtension, Transaction, params};
use serde_json::{Value, json};
use std::collections::{HashMap, HashSet};

/// Canonicalizes record working directories outside the global `Core` lock,
/// caching each raw `cwd` string once per discovery pass.
pub fn resolve_records(
    entry: &Entry,
    records: Vec<Record>,
    cache: &mut HashMap<String, Option<String>>,
) -> Vec<(Record, String)> {
    let mut resolved = Vec::with_capacity(records.len());
    for record in records {
        if record.native.is_empty() {
            continue;
        }
        let dir = if let Some(cached) = cache.get(&record.cwd) {
            cached.clone()
        } else {
            let resolved_dir = entry
                .directory(&record.cwd)
                .and_then(|p| p.to_str().map(str::to_owned));
            cache.insert(record.cwd.clone(), resolved_dir.clone());
            resolved_dir
        };
        if let Some(cwd) = dir {
            resolved.push((record, cwd));
        }
    }
    resolved
}

/// Imports a chunk of pre-resolved `(Record, canonical_cwd)` pairs in one transaction,
/// caching project lookups and skipping unchanged updates.
/// Returns `(updated, sid)` for the newest newly inserted root session in this batch.
pub fn import_batch(
    tx: &Transaction,
    e: &Entry,
    records: Vec<(Record, String)>,
    can_load: bool,
    can_resume: bool,
) -> Api<Option<(i64, String)>> {
    let mut project_cache: HashMap<String, Option<String>> = HashMap::new();
    let mut suppressed_stmt = tx.prepare_cached(
        "SELECT EXISTS(SELECT 1 FROM project_tombstones WHERE harness_id=? AND directory=?)",
    )?;
    let mut project_find_stmt =
        tx.prepare_cached("SELECT id FROM projects WHERE harness_id=? AND directory=?")?;
    let mut tombstone_stmt = tx.prepare_cached(
        "SELECT EXISTS(SELECT 1 FROM tombstones WHERE harness_id=? AND native=?)",
    )?;
    let mut existing_stmt = tx.prepare_cached(
        "SELECT id, project_id, directory, title, local_title, updated, native_parent, active IS NOT NULL, history
         FROM sessions WHERE harness_id=? AND native=?",
    )?;
    let mut update_stmt = tx.prepare_cached(
        "UPDATE sessions SET directory=?, project_id=?, title=?, updated=?, native_parent=? WHERE id=?",
    )?;
    let mut insert_stmt = tx.prepare_cached(
        "INSERT INTO sessions(id,harness_id,project_id,directory,title,created,updated,native,read_only,native_parent)
         VALUES(?1,?2,?3,?4,?5,?6,?6,?7,?8,?9)",
    )?;
    let mut msg_count_stmt =
        tx.prepare_cached("SELECT count(*) FROM messages WHERE session_id=?")?;

    let mut newest_root: Option<(i64, String)> = None;
    for (record, cwd) in records {
        if record.native.is_empty() {
            continue;
        }
        let project = if let Some(cached) = project_cache.get(&cwd) {
            match cached {
                Some(id) => id.clone(),
                None => continue,
            }
        } else if suppressed_stmt.query_row(params![e.id, cwd], |r| r.get::<_, bool>(0))? {
            project_cache.insert(cwd, None);
            continue;
        } else {
            let pid = match project_find_stmt
                .query_row(params![e.id, cwd], |r| r.get::<_, String>(0))
                .optional()?
            {
                Some(id) => id,
                None => crate::projects::register(tx, &e.id, &cwd)?,
            };
            project_cache.insert(cwd.clone(), Some(pid.clone()));
            pid
        };
        if tombstone_stmt.query_row(params![e.id, record.native], |r| r.get::<_, bool>(0))? {
            continue;
        }
        let existing = existing_stmt
            .query_row(params![e.id, record.native], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                    r.get::<_, String>(3)?,
                    r.get::<_, i64>(4)?,
                    r.get::<_, i64>(5)?,
                    r.get::<_, Option<String>>(6)?,
                    r.get::<_, bool>(7)?,
                    r.get::<_, bool>(8)?,
                ))
            })
            .optional()?;
        if let Some((
            sid,
            old_project,
            old_dir,
            old_title,
            local_title,
            old_updated,
            old_parent,
            active,
            has_history,
        )) = existing
        {
            let new_title = if local_title == 0 {
                record.title.as_deref().unwrap_or(&old_title)
            } else {
                &old_title
            };
            let new_updated = record.updated.map_or(old_updated, |u| old_updated.max(u));
            let new_parent = record.parent.as_deref().or(old_parent.as_deref());
            if old_dir != cwd
                || old_project != project
                || old_title != new_title
                || old_updated != new_updated
                || old_parent.as_deref() != new_parent
            {
                update_stmt.execute(params![
                    cwd,
                    project,
                    new_title,
                    new_updated,
                    new_parent,
                    sid
                ])?;
            }
            if let Some(history) = record.transcript
                && !active
            {
                let needs_reconcile = !has_history
                    || record.updated.is_none()
                    || record.updated.is_some_and(|u| u > old_updated)
                    || msg_count_stmt.query_row([&sid], |r| r.get::<_, i64>(0))?
                        != history.len() as i64;
                if needs_reconcile {
                    reconcile(tx, &e.id, &sid, history)?;
                }
            }
        } else {
            let sid = id("ses");
            let timestamp = record.updated.unwrap_or_else(now);
            let title = record.title.as_deref().unwrap_or("Terminal session");
            let writable = can_load || (can_resume && record.transcript.is_some());
            insert_stmt.execute(params![
                sid,
                e.id,
                project,
                cwd,
                title,
                timestamp,
                record.native,
                !writable,
                record.parent
            ])?;
            if record.parent.is_none()
                && newest_root.as_ref().is_none_or(|(ts, _)| timestamp >= *ts)
            {
                newest_root = Some((timestamp, sid.clone()));
            }
            if let Some(history) = record.transcript {
                reconcile(tx, &e.id, &sid, history)?;
            }
        }
    }
    Ok(newest_root)
}
struct Old {
    message: Message,
    imported: bool,
}

fn image_refs(body: &Value) -> impl Iterator<Item = &str> {
    body["files"]
        .as_array()
        .into_iter()
        .flatten()
        .filter(|f| {
            f["mime"]
                .as_str()
                .is_some_and(|mime| mime.starts_with("image/"))
        })
        .filter_map(|f| f["uri"].as_str().filter(|uri| uri.starts_with("media:")))
}

/// Repair imported copies left by older gateways. If the admitted prompt is
/// next in the transcript with the same text and images, retain its ID and metadata.
pub(crate) fn recover_codex_image_replays(tx: &Transaction) -> Api<()> {
    let replays = tx
        .prepare(
            "SELECT m.seq FROM messages m JOIN sessions s ON s.id=m.session_id
             WHERE s.harness_id='codex' AND m.imported=1
               AND instr(m.body,'[@image](data:image/')>0 AND json_extract(m.body,'$.type')='user'",
        )?
        .query_map([], |r| r.get::<_, i64>(0))?
        .collect::<Result<Vec<_>, _>>()?;
    for seq in replays {
        let (sid, native, raw): (String, Option<String>, String) = tx.query_row(
            "SELECT session_id,native,body FROM messages WHERE seq=?",
            [seq],
            |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
        )?;
        let mut replay: Value = serde_json::from_str(&raw)?;
        if !restore_codex_replay_images(tx, &mut replay)? {
            continue;
        }
        let next: Option<(i64, Option<String>, String, bool)> = tx
            .query_row(
                "SELECT seq,native,body,imported FROM messages
                 WHERE session_id=? AND seq>? AND json_extract(body,'$.type')!='idle'
                 ORDER BY seq LIMIT 1",
                params![sid, seq],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .optional()?;
        if let Some((next_seq, next_native, raw, false)) = next
            && (next_native.is_none() || next_native == native)
        {
            let admitted: Value = serde_json::from_str(&raw)?;
            if admitted["type"] == "user"
                && replay["text"] == admitted["text"]
                && image_refs(&replay).eq(image_refs(&admitted))
            {
                tx.execute("DELETE FROM messages WHERE seq=?", [seq])?;
                tx.execute(
                    "UPDATE messages SET native=coalesce(native,?) WHERE seq=?",
                    params![native, next_seq],
                )?;
                continue;
            }
        }
        tx.execute(
            "UPDATE messages SET body=? WHERE seq=?",
            params![replay.to_string(), seq],
        )?;
    }
    Ok(())
}

pub fn reconcile(tx: &Transaction, harness: &str, sid: &str, mut rows: Vec<Message>) -> Api<()> {
    let mut stmt =
        tx.prepare("SELECT native,body,imported FROM messages WHERE session_id=? ORDER BY seq")?;
    let old = stmt
        .query_map([sid], |r| {
            Ok((
                r.get::<_, Option<String>>(0)?,
                r.get::<_, String>(1)?,
                r.get(2)?,
            ))
        })?
        .map(|r| {
            let (native, s, imported) = r?;
            Ok(Old {
                message: Message {
                    native,
                    body: serde_json::from_str(&s)?,
                },
                imported,
            })
        })
        .collect::<Api<Vec<_>>>()?;
    let mut used = HashSet::new();
    let mut assignments = vec![];
    for m in &mut rows {
        let restored_images = harness == "codex" && restore_codex_replay_images(tx, &mut m.body)?;
        let compatible = |i: usize, o: &Old| {
            !used.contains(&i)
                && o.message.body["type"] == m.body["type"]
                && (o.message.body["type"] != "assistant"
                    || o.message.body["metadata"]["gatewayCommand"].is_null())
        };
        let matched = old
            .iter()
            .enumerate()
            .position(|(i, o)| {
                compatible(i, o) && m.native.is_some() && m.native == o.message.native
            })
            .or_else(|| {
                old.iter().enumerate().position(|(i, o)| {
                    compatible(i, o)
                        && (m.native.is_none() || o.message.native.is_none())
                        && (m.body["type"] != "user" || m.body["text"] == o.message.body["text"])
                        && (!restored_images || image_refs(&m.body).eq(image_refs(&o.message.body)))
                })
            });
        if let Some(i) = matched {
            used.insert(i);
            let prior = &old[i].message;
            let mut merged = prior.body.clone();
            for (k, v) in m.body.as_object().ok_or(INTERNAL)? {
                let admitted_user_field = !old[i].imported
                    && prior.body["type"] == "user"
                    && matches!(k.as_str(), "text" | "files" | "metadata")
                    && merged.get(k).is_some();
                if k != "id" && !admitted_user_field {
                    merged[k] = v.clone();
                }
            }
            if let Some(parts) = merged.get_mut("content").and_then(Value::as_array_mut) {
                for p in parts {
                    if let Some(previous) = prior.body["content"].as_array().and_then(|a| {
                        a.iter().find(|q| {
                            q["type"] == p["type"]
                                && if p["type"] == "tool" {
                                    p["id"] == q["id"]
                                } else {
                                    p["ordinal"] == q["ordinal"]
                                }
                        })
                    }) {
                        p["id"] = previous["id"].clone();
                    }
                }
            }
            m.body = merged;
            if m.native.is_none() {
                m.native = prior.native.clone();
            }
        }
        assignments.push(matched);
    }
    tx.execute("DELETE FROM messages WHERE session_id=?", [sid])?;
    let write = |m: &Message, imported: bool| -> Api<()> {
        tx.execute(
            "INSERT INTO messages(session_id,id,native,body,imported) VALUES(?,?,?,?,?)",
            params![
                sid,
                m.body["id"].as_str(),
                m.native,
                m.body.to_string(),
                imported
            ],
        )?;
        Ok(())
    };
    let mut remaining = old
        .iter()
        .enumerate()
        .filter(|(i, o)| !used.contains(i) && !o.imported)
        .peekable();
    for (m, matched) in rows.iter().zip(assignments) {
        if let Some(idx) = matched {
            while remaining.peek().is_some_and(|(i, _)| *i < idx) {
                let (_, o) = remaining.next().unwrap();
                write(&o.message, false)?;
            }
        }
        write(m, matched.is_none_or(|i| old[i].imported))?;
    }
    for (_, o) in remaining {
        write(&o.message, false)?;
    }
    tx.execute("UPDATE sessions SET history=1 WHERE id=?", [sid])?;
    Ok(())
}
pub fn replay(updates: &[Value]) -> Vec<Message> {
    let mut p = Projection::default();
    for u in updates {
        p.apply(u, &mut vec![]);
    }
    p.rows
}
pub fn native(db: &rusqlite::Connection, sid: &str) -> Api<(String, String, bool)> {
    db.query_row(
        "SELECT native,directory,history FROM sessions WHERE id=? AND native IS NOT NULL",
        [sid],
        |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
    )
    .optional()?
    .ok_or(MISSING)
}
pub fn setup_record(result: &Value) -> Value {
    let mut catalog = json!({});
    for k in ["configOptions", "modes", "models", "availableCommands"] {
        if let Some(v) = result.get(k) {
            catalog[k] = v.clone();
        }
    }
    catalog
}
