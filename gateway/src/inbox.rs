use crate::{
    config::Entry,
    http::Scope,
    mock::Prompt,
    sessions::{Output, owned},
    store::*,
};
use axum::{
    Extension, Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, patch},
};
use rusqlite::{OptionalExtension, Transaction, params};
use serde_json::{Value, json};

fn valid(d: &str) -> Api<()> {
    if matches!(d, "queue" | "steer") {
        Ok(())
    } else {
        Err(BAD)
    }
}
fn item(id: &str, d: &str, p: Value) -> Value {
    json!({"id":id,"type":"user","delivery":d,"payload":p})
}
pub async fn enqueue(
    g: Gateway,
    e: Entry,
    sid: String,
    p: Prompt,
    command: Option<String>,
) -> Api<StatusCode> {
    let d = p.delivery.as_deref().ok_or(BAD)?;
    valid(d)?;
    if p.id.is_empty() {
        return Err(BAD);
    }
    let session = sid.clone();
    let owner = e.clone();
    let mid = p.id.clone();
    if g.run(move|c|{
        owned(&c.db,&owner,&session)?;
        Ok(c.db.query_row("SELECT EXISTS(SELECT 1 FROM inbox WHERE sid=?1 AND id=?2 UNION ALL SELECT 1 FROM messages WHERE session_id=?1 AND id=?2 AND json_extract(body,'$.type')='user')",params![session,mid],|r|r.get(0))?)
    }).await?{kick(g,sid);return Ok(StatusCode::NO_CONTENT);}
    if e.host.is_some() {
        crate::acp::routes::validate_prompt(&g, &e, &sid, &p).await?;
    } else {
        crate::sessions::executable(&e)?;
    }
    let sid2 = sid.clone();
    g.run(move |c| {
        let d = p.delivery.as_deref().unwrap();
        let mut payload = serde_json::to_value(&p)?;
        if let Some(name) = command {
            payload["command"] = json!(name);
        }
        c.commit(|tx, out| {
            let s = owned(tx, &e, &sid2)?;
            if s["readOnly"] == true {
                return Err(crate::acp::READ_ONLY);
            }
            let existing: Option<String> = tx
                .query_row(
                    "SELECT json_extract(body,'$.type') FROM messages WHERE session_id=? AND id=?",
                    params![sid2, p.id],
                    |r| r.get(0),
                )
                .optional()?;
            if let Some(t) = existing {
                return if t == "user" { Ok(()) } else { Err(CONFLICT) };
            }
            if tx.execute(
                "INSERT INTO inbox(sid,id,delivery,body) VALUES(?,?,?,?) ON CONFLICT DO NOTHING",
                params![sid2, p.id, d, payload.to_string()],
            )? > 0
            {
                out.push(event(
                    "session.inbox.enqueued",
                    &e.id,
                    &sid2,
                    json!({"inboxID":p.id,"item":item(&p.id,d,payload)}),
                ));
            }
            Ok(())
        })
    })
    .await?;
    kick(g, sid);
    Ok(StatusCode::NO_CONTENT)
}
/// Enqueues a synthetic steer follow-up message (for example, the reason typed when rejecting a
/// permission request) within the caller's SQLite transaction. Skips read-only sessions.
pub fn enqueue_followup(
    tx: &Transaction,
    out: &mut Vec<Value>,
    e: &Entry,
    sid: &str,
    text: String,
) -> Api<bool> {
    let s = owned(tx, e, sid)?;
    if s["readOnly"] == true {
        return Ok(false);
    }
    let p = Prompt {
        delivery: Some("steer".into()),
        dispatched: false,
        id: id("msg"),
        text,
        metadata: None,
        files: None,
        agents: None,
        skills: None,
    };
    let payload = serde_json::to_value(&p)?;
    if tx.execute(
        "INSERT INTO inbox(sid,id,delivery,body) VALUES(?,?,?,?) ON CONFLICT DO NOTHING",
        params![sid, p.id, "steer", payload.to_string()],
    )? > 0
    {
        out.push(event(
            "session.inbox.enqueued",
            &e.id,
            sid,
            json!({"inboxID":p.id,"item":item(&p.id,"steer",payload)}),
        ));
        return Ok(true);
    }
    Ok(false)
}
pub fn materialize(
    tx: &Transaction,
    out: &mut Vec<Value>,
    e: &Entry,
    sid: &str,
    p: &Prompt,
) -> Api<()> {
    if p.dispatched {
        if tx.execute(
            "UPDATE inbox SET status='delivered' WHERE sid=? AND id=? AND status IN ('dispatching','steering')",
            params![sid, p.id],
        )? != 1
        {
            return Err(CONFLICT);
        }
        out.push(event(
            "session.inbox.delivered",
            &e.id,
            sid,
            json!({"inboxID":p.id}),
        ));
    } else if tx.query_row(
        "SELECT EXISTS(SELECT 1 FROM inbox WHERE sid=? AND (status IN ('pending','steering','dispatching') OR id=?))",
        params![sid, p.id],
        |r| r.get::<_, bool>(0),
    )? {
        return Err(CONFLICT);
    }
    Ok(())
}
// Claim under the same core lock as prompt admission. Only one handoff per session
// may be awaiting a runner, even if several REST requests wake it concurrently.
struct Head {
    id: String,
    delivery: String,
    payload: String,
    harness: String,
    active: Option<String>,
    superseded: bool,
}
fn claim(
    c: &mut Core,
    sid: &str,
) -> Api<Option<(Entry, Prompt, Option<crate::acp::routes::Steering>)>> {
    let head =
        c.db.query_row(
            "SELECT i.id,i.delivery,i.body,s.harness_id,s.active,s.superseded IS NOT NULL
         FROM inbox i JOIN sessions s ON s.id=i.sid
         WHERE i.sid=? AND s.project_id NOT IN (SELECT id FROM deleting_projects)
         AND i.status='pending' AND NOT EXISTS
         (SELECT 1 FROM inbox WHERE sid=i.sid AND status IN ('dispatching','steering'))
         ORDER BY i.delivery='steer' DESC,i.seq LIMIT 1",
            [sid],
            |r| {
                Ok(Head {
                    id: r.get(0)?,
                    delivery: r.get(1)?,
                    payload: r.get(2)?,
                    harness: r.get(3)?,
                    active: r.get(4)?,
                    superseded: r.get(5)?,
                })
            },
        )
        .optional()?;
    let Some(head) = head else {
        return Ok(None);
    };
    let e = c.scope(Some(&head.harness))?;
    let mut p: Prompt = serde_json::from_str(&head.payload)?;
    p.dispatched = true;
    if let Some(active) = head.active {
        if head.delivery != "steer" || head.superseded {
            return Ok(None);
        }
        if let Some(w) = crate::acp::routes::steering_worker(c, &e, sid) {
            c.db.execute(
                "UPDATE inbox SET status='steering' WHERE sid=? AND id=?",
                params![sid, head.id],
            )?;
            let job = crate::acp::routes::steer(c, &w, &e, &p);
            if job.is_err() {
                c.db.execute(
                    "UPDATE inbox SET status='pending' WHERE sid=? AND id=?",
                    params![sid, head.id],
                )?;
            }
            return Ok(Some((e, p, Some(job?))));
        }
        crate::acp::routes::supersede(c, &e, sid)?;
        c.db.execute(
            "UPDATE sessions SET superseded=? WHERE id=?",
            params![active, sid],
        )?;
        return Ok(None);
    }
    c.db.execute(
        "UPDATE inbox SET status='dispatching' WHERE sid=? AND id=?",
        params![sid, head.id],
    )?;
    Ok(Some((e, p, None)))
}
pub fn kick(g: Gateway, sid: String) {
    tokio::spawn(async move {
        let key = sid.clone();
        let Ok(Some((e, p, steering))) = g.run(move |c| claim(c, &key)).await else {
            return;
        };
        let mid = p.id.clone();
        if let Some(job) = steering {
            match job.rx.await {
                Ok(Ok(_)) => {
                    let _ = crate::acp::routes::confirm_steer(&g, &e, &sid, &p, job.user).await;
                }
                err => {
                    let lost =
                        matches!(err, Err(_) | Ok(Err(crate::acp::transport::Failure::Lost)));
                    let key = sid.clone();
                    let _ = g
                        .run(move |c| {
                            if lost {
                                c.commit(|tx, out| {
                                    tx.execute(
                                        "UPDATE inbox SET status='cancelled' WHERE sid=? AND id=?",
                                        params![key, mid],
                                    )?;
                                    out.push(event(
                                        "session.inbox.cancelled",
                                        &e.id,
                                        &key,
                                        json!({"inboxID":mid}),
                                    ));
                                    Ok(())
                                })?;
                            } else {
                                c.db.execute(
                                    "UPDATE inbox SET status='pending' WHERE sid=? AND id=?",
                                    params![key, mid],
                                )?;
                                let active = c.db.query_row(
                                    "SELECT active FROM sessions WHERE id=?",
                                    [&key],
                                    |r| r.get::<_, Option<String>>(0),
                                )?;
                                if let Some(active) = active {
                                    crate::acp::routes::supersede(c, &e, &key)?;
                                    c.db.execute(
                                        "UPDATE sessions SET superseded=? WHERE id=?",
                                        params![active, key],
                                    )?;
                                }
                            }
                            Ok(())
                        })
                        .await;
                }
            }
            kick(g, sid);
        } else if crate::mock::dispatch(g.clone(), e, sid.clone(), p)
            .await
            .is_err()
        {
            let _=g.run(move|c|{
                c.db.execute("UPDATE inbox SET status='pending' WHERE sid=? AND id=? AND status='dispatching'",params![sid,mid])?;
                Ok(())
            }).await;
        }
    });
}
pub async fn resume(g: &Gateway) -> anyhow::Result<()> {
    let sessions = g
        .run(|c| {
            c.db.execute(
                "UPDATE inbox SET status='cancelled' WHERE status='steering'",
                [],
            )?;
            // A regular dispatch materializes the message in the same commit as its handoff.
            c.db.execute(
                "UPDATE inbox SET status='pending' WHERE status='dispatching'",
                [],
            )?;
            Ok(c.db
                .prepare("SELECT DISTINCT sid FROM inbox WHERE status='pending'")?
                .query_map([], |r| r.get::<_, String>(0))?
                .collect::<rusqlite::Result<Vec<_>>>()?)
        })
        .await
        .map_err(|_| anyhow::anyhow!("could not recover inbox"))?;
    for sid in sessions {
        kick(g.clone(), sid);
    }
    Ok(())
}
async fn list(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Path(sid): Path<String>,
) -> Output {
    g.run(move|c|{
        let e=c.scope(scope.0.as_deref())?;owned(&c.db,&e,&sid)?;
        let mut rows=vec![]; let mut stmt=c.db.prepare("SELECT id,delivery,body FROM inbox WHERE sid=? AND status IN ('pending','dispatching','steering') ORDER BY delivery='steer' DESC,seq")?;
        for r in stmt.query_map([sid],|r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?,r.get::<_,String>(2)?)))?{let (id,d,p)=r?;rows.push(item(&id,&d,serde_json::from_str(&p)?));}
        Ok(Json(json!({"data":rows})))
    }).await
}
async fn edit(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Path((sid, id)): Path<(String, String)>,
    method: axum::http::Method,
    body: Option<Json<Value>>,
) -> Api<StatusCode> {
    let key = sid.clone();
    g.run(move |c| {
        let e = c.scope(scope.0.as_deref())?;
        c.commit(|tx, out| {
            owned(tx, &e, &key)?;
            let del = method == axum::http::Method::DELETE;
            let pending: Option<(String, bool)> = tx
                .query_row(
                    "SELECT status,json_type(body,'$.command')='text' IS TRUE FROM inbox WHERE sid=? AND id=?",
                    params![key, id],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )
                .optional()?;
            let state = pending.as_ref().map(|(state, _)| state.as_str());
            if state != Some("pending") {
                return if del && !matches!(state, Some("dispatching" | "steering")) {
                    Ok(())
                } else {
                    Err(CONFLICT)
                };
            }
            if del {
                tx.execute(
                    "UPDATE inbox SET status='cancelled' WHERE sid=? AND id=?",
                    params![key, id],
                )?;
            } else {
                let d = body
                    .as_ref()
                    .and_then(|b| b["delivery"].as_str())
                    .ok_or(BAD)?;
                valid(d)?;
                if d == "steer" && pending.is_some_and(|(_, command)| command) {
                    return Err(CONFLICT);
                }
                tx.execute(
                    "UPDATE inbox SET delivery=? WHERE sid=? AND id=?",
                    params![d, key, id],
                )?;
            }
            out.push(event(
                if del {
                    "session.inbox.cancelled"
                } else {
                    "session.inbox.delivery.changed"
                },
                &e.id,
                &key,
                json!({"inboxID":id}),
            ));
            Ok(())
        })
    })
    .await?;
    kick(g, sid);
    Ok(StatusCode::NO_CONTENT)
}
pub fn routes() -> Router<Gateway> {
    Router::new()
        .route("/api/session/{sid}/inbox", get(list))
        .route("/api/session/{sid}/inbox/{id}", patch(edit).delete(edit))
}
