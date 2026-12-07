use super::{UNSUPPORTED, catalog, workspace};
use crate::{config::Entry, sessions::owned, store::*};
use axum::http::StatusCode;
use rusqlite::{Connection, OptionalExtension, params};
use serde_json::{Value, json};
use std::path::Path;

#[derive(Clone, Copy)]
pub(super) enum Information {
    Status,
    Context,
    Usage,
    Skills,
    Mcp,
    Agents,
}

pub(super) fn informational(harness: &str, name: &str, text: &str) -> Option<Information> {
    if name == "status" {
        return Some(Information::Status);
    }
    if !text.trim().is_empty() {
        return None;
    }
    match (harness, name) {
        ("claude", "context") => Some(Information::Context),
        ("claude", "usage") => Some(Information::Usage),
        ("claude", "list-agents") => Some(Information::Agents),
        ("codex", "skills") => Some(Information::Skills),
        ("claude" | "codex", "mcp") => Some(Information::Mcp),
        _ => None,
    }
}

pub(super) fn require_advertised(
    db: &Connection,
    e: &Entry,
    sid: &str,
    session: &Value,
    name: &str,
) -> Api<()> {
    check_advertised(&native_commands(db, e, sid, session)?, name)
}

fn native_commands(db: &Connection, e: &Entry, sid: &str, session: &Value) -> Api<Vec<Value>> {
    let c = catalog::for_session(db, sid)?;
    match c["availableCommands"].as_array() {
        Some(commands) => Ok(commands.clone()),
        None => workspace::cached(
            db,
            &e.id,
            session["location"]["directory"].as_str().ok_or(LOCATION)?,
            "command",
        ),
    }
}

fn check_advertised(choices: &[Value], name: &str) -> Api<()> {
    if choices.is_empty() {
        return Err(UNSUPPORTED);
    }
    if !choices.iter().any(|cmd| cmd["name"] == name) {
        return Err(MISSING);
    }
    Ok(())
}

pub(super) async fn respond_if_local(
    g: Gateway,
    e: Entry,
    sid: String,
    mid: String,
    command: Information,
) -> Api<Option<StatusCode>> {
    g.run(move |c| {
        c.commit(|tx, events| {
            let session = owned(tx, &e, &sid)?;
            let name = command.name();
            let queued: Option<Option<String>> = tx.query_row(
                "SELECT json_extract(body,'$.command') FROM inbox WHERE sid=? AND id=?",
                params![sid, mid], |r| r.get(0),
            ).optional()?;
            if let Some(queued) = queued {
                return if queued.as_deref() == Some(name) {
                    Ok(Some(StatusCode::NO_CONTENT))
                } else {
                    Err(CONFLICT)
                };
            }
            let existing: Option<Option<String>> = tx
                .query_row(
                    "SELECT CASE WHEN json_extract(body,'$.type')='assistant'
                     THEN json_extract(body,'$.metadata.gatewayCommand') END
                 FROM messages WHERE session_id=? AND id=?",
                    params![sid, mid],
                    |r| r.get(0),
                )
                .optional()?;
            if let Some(existing) = existing {
                return if existing.as_deref() == Some(name) {
                    Ok(Some(StatusCode::NO_CONTENT))
                } else {
                    Err(CONFLICT)
                };
            }
            let choices = native_commands(tx, &e, &sid, &session)?;
            let advertised = check_advertised(&choices, name);
            let native = advertised.is_ok();
            if !matches!(command, Information::Status) {
                advertised?;
            }
            let active: bool = tx.query_row(
                "SELECT active IS NOT NULL FROM sessions WHERE id=?",
                [&sid],
                |r| r.get(0),
            )?;
            if native && !active && session["readOnly"] != true {
                return Ok(None);
            }
            let mut text = command.render(tx, &e, &sid, &session, active)?;
            if active && native && matches!(command, Information::Status) {
                text.push_str("\n\nNote: Run is active. Send `/status` while idle for native harness plan usage.");
            }
            insert_message(
                tx,
                &sid,
                &json!({
                    "id":mid,"type":"assistant","metadata":{"gatewayCommand":name},
                    "content":[{"type":"text","id":id("part"),"ordinal":0,"text":text}]
                }),
            )?;
            events.push(event(
                "session.message.content.updated",
                &e.id,
                &sid,
                json!({"messageID":mid}),
            ));
            Ok(Some(StatusCode::NO_CONTENT))
        })
    })
    .await
}

impl Information {
    fn name(self) -> &'static str {
        match self {
            Self::Status => "status",
            Self::Context => "context",
            Self::Usage => "usage",
            Self::Skills => "skills",
            Self::Mcp => "mcp",
            Self::Agents => "list-agents",
        }
    }

    fn render(
        self,
        db: &Connection,
        e: &Entry,
        sid: &str,
        session: &Value,
        active: bool,
    ) -> Api<String> {
        let directory = session["location"]["directory"].as_str().ok_or(LOCATION)?;
        let detail = match self {
            Self::Status | Self::Context | Self::Usage => {
                let c = catalog::for_session(db, sid)?;
                let mut lines = vec![];
                if matches!(self, Self::Status) {
                    let queued: i64 = db.query_row(
                        "SELECT count(*) FROM inbox WHERE sid=? AND status IN ('pending','dispatching','steering')",
                        [sid], |r| r.get(0),
                    )?;
                    let model = session["model"]["id"].as_str().unwrap_or("Unavailable");
                    let model = match session["model"]["variant"].as_str() {
                        Some(variant) => format!("{model} ({variant})"),
                        None => model.to_owned(),
                    };
                    lines.extend([
                        format!("Harness: {}", safe_text(&e.name)),
                        format!("Run: {}", if active { "Active" } else { "Idle" }),
                        format!("Workspace: {}", safe_text(directory)),
                        format!("Model: {}", safe_text(&model)),
                        format!(
                            "Agent / mode: {}",
                            safe_text(session["agent"].as_str().unwrap_or("Unavailable"))
                        ),
                        format!("Queued inputs: {queued}"),
                    ]);
                }
                lines.push(format!(
                    "Latest context: {}",
                    context(db, sid, &c, session)?
                ));
                if matches!(self, Self::Usage) {
                    lines.push(match c["cost"].as_f64() {
                        Some(cost) => format!("Session cost: ${cost:.4} USD"),
                        None => "Session cost: Unavailable".into(),
                    });
                    lines.push("Account usage and limits are unavailable in LiNEBREAK.".into());
                }
                lines.join("\n")
            }
            Self::Skills | Self::Mcp => {
                let kind = if matches!(self, Self::Skills) {
                    "skill"
                } else {
                    "mcp"
                };
                let rows = workspace::inventory(db, e, Some(Path::new(directory)), kind)?;
                if rows.is_empty() {
                    if kind == "skill" {
                        "No skills reported.".into()
                    } else {
                        "No MCP servers reported.".into()
                    }
                } else {
                    rows.iter()
                        .filter_map(|row| {
                            let name = safe_text(row["name"].as_str()?);
                            Some(match row["status"]["status"].as_str() {
                                Some(state) => format!("• {name}: {}", safe_text(state)),
                                None => format!("• {name}"),
                            })
                        })
                        .collect::<Vec<_>>()
                        .join("\n")
                }
            }
            Self::Agents => {
                let mut stmt = db.prepare(
                    "SELECT title,active IS NOT NULL FROM sessions AS other
                     WHERE harness_id=?1 AND directory=?2 AND id!=?3 AND archived IS NULL
                       AND (active IS NOT NULL OR native_parent=(SELECT native FROM sessions WHERE id=?3))
                     ORDER BY updated DESC",
                )?;
                let rows = stmt
                    .query_map(params![e.id, directory, sid], |r| {
                        let title = r.get::<_, String>(0)?;
                        let status = if r.get::<_, bool>(1)? {
                            "Active"
                        } else {
                            "Idle"
                        };
                        Ok(format!("• {}: {status}", safe_text(&title)))
                    })?
                    .collect::<rusqlite::Result<Vec<_>>>()?;
                if rows.is_empty() {
                    "No active workspace sessions or child sessions known to LiNEBREAK.".into()
                } else {
                    rows.join("\n")
                }
            }
        };
        Ok(format!("**/{}**\n\n```text\n{detail}\n```", self.name()))
    }
}

fn safe_text(value: &str) -> String {
    value
        .chars()
        .map(|c| if c.is_control() { ' ' } else { c })
        .collect()
}

fn context(db: &Connection, sid: &str, c: &Value, session: &Value) -> Api<String> {
    let size = session["model"]["id"]
        .as_str()
        .and_then(|id| catalog::context_limit(c, id))
        .or_else(|| c["usage"]["size"].as_u64().filter(|n| *n > 0));
    let used = match c["usage"]["used"].as_u64() {
        Some(used) => Some(used),
        None => {
            let tokens: Option<String> = db
                .query_row(
                    "SELECT json_extract(body,'$.tokens') FROM messages WHERE session_id=?
                 AND json_type(body,'$.tokens')='object' ORDER BY seq DESC LIMIT 1",
                    [sid],
                    |r| r.get(0),
                )
                .optional()?;
            tokens
                .as_deref()
                .map(serde_json::from_str::<Value>)
                .transpose()?
                .as_ref()
                .and_then(catalog::token_total)
        }
    };
    Ok(match (used, size) {
        (Some(used), Some(size)) => format!("{used} / {size} tokens"),
        (Some(used), None) => format!("{used} tokens used"),
        (None, Some(size)) => format!("{size} token window, usage unavailable"),
        (None, None) => "Unavailable".into(),
    })
}
