use super::{
    projection::{Message, Projection},
    scanner::Record,
};
use crate::{config::Entry, store::*};
use rusqlite::{OptionalExtension, Transaction, params};
use serde_json::{Value, json};
use std::collections::HashSet;

pub fn import(tx: &Transaction, e: &Entry, record: Record, writable: bool) -> Api<()> {
    let Some(dir) = e.directory(&record.cwd) else {
        return Ok(());
    };
    let Some(cwd) = dir.to_str() else {
        return Ok(());
    };
    let native = &record.native;
    if native.is_empty()
        || crate::projects::suppressed(tx, &e.id, cwd)?
        || tx.query_row(
            "SELECT EXISTS(SELECT 1 FROM tombstones WHERE harness_id=? AND native=?)",
            params![e.id, native],
            |r| r.get::<_, bool>(0),
        )?
    {
        return Ok(());
    }
    let project = crate::projects::register(tx, &e.id, cwd)?;
    let timestamp = record.updated.unwrap_or_else(now);
    let sid:String=tx.query_row("INSERT INTO sessions(id,harness_id,project_id,directory,title,created,updated,native,read_only,native_parent)
        VALUES(?1,?2,?3,?4,coalesce(?5,'Terminal session'),?6,?6,?7,?8,?9)
        ON CONFLICT(harness_id,native) DO UPDATE SET directory=excluded.directory,project_id=excluded.project_id,
        title=CASE WHEN local_title=0 THEN coalesce(?5,title) ELSE title END,
        updated=max(updated,coalesce(?10,updated)),native_parent=coalesce(?9,native_parent) RETURNING id",
        params![id("ses"),e.id,project,cwd,record.title,timestamp,native,!writable,record.parent,record.updated],|r|r.get(0))?;
    if let Some(history) = record.transcript {
        let active: bool = tx.query_row(
            "SELECT active IS NOT NULL FROM sessions WHERE id=?",
            [&sid],
            |r| r.get(0),
        )?;
        if !active {
            reconcile(tx, &sid, history)?;
        }
    }
    Ok(())
}
struct Old {
    message: Message,
    imported: bool,
}
pub fn reconcile(tx: &Transaction, sid: &str, mut rows: Vec<Message>) -> Api<()> {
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
