use crate::{
    http::Scope,
    sessions::{executable, owned},
    store::*,
};
use axum::{
    Extension, Json,
    extract::{Path, State},
    http::StatusCode,
};
use rusqlite::{OptionalExtension, params};
use serde::Deserialize;
use serde_json::{Value, json};
use std::sync::Arc;
use tokio::sync::oneshot;

#[derive(Clone, Deserialize, serde::Serialize)]
pub struct Prompt {
    pub delivery: Option<String>,
    #[serde(skip)]
    pub dispatched: bool,
    pub id: String,
    pub text: String,
    pub metadata: Option<serde_json::Map<String, Value>>,
    pub files: Option<Vec<Value>>,
    pub agents: Option<Vec<Value>>,
    pub skills: Option<Vec<Value>>,
}
impl Prompt {
    pub fn user_message(&self) -> Value {
        let mut user = json!({"id":self.id,"type":"user","text":self.text});
        if let Some(files) = &self.files {
            user["files"] = json!(files);
        }
        if let Some(metadata) = &self.metadata {
            user["metadata"] = json!(metadata);
        }
        for (key, mentions) in [("agents", &self.agents), ("skills", &self.skills)] {
            if let Some(items) = mentions {
                user[key] = json!(items);
                user["metadata"][key] = json!(items);
            }
        }
        user
    }
}
struct Turn {
    h: String,
    sid: String,
    mid: String,
    part: String,
    text: String,
}
impl Turn {
    fn frame(&self, kind: &str, mut fields: Value) -> Value {
        fields["assistantMessageID"] = json!(self.mid);
        event(kind, &self.h, &self.sid, fields)
    }
    fn text_frame(&self, kind: &str, mut fields: Value) -> Value {
        fields["ordinal"] = json!(0);
        fields["partID"] = json!(self.part);
        self.frame(kind, fields)
    }
}

fn admit(c: &mut Core, scope: Scope, sid: String, p: Prompt) -> Api<Option<Arc<Turn>>> {
    c.require_service_ready()?;
    let e = c.scope(scope.0.as_deref())?;
    c.commit(|tx, out| {
        owned(tx, &e, &sid)?;
        if p.id.is_empty() {
            return Err(BAD);
        }
        let existing: Option<String> = tx
            .query_row(
                "SELECT json_extract(body,'$.type') FROM messages WHERE session_id=? AND id=?",
                params![sid, p.id],
                |r| r.get(0),
            )
            .optional()?;
        if let Some(kind) = existing {
            return if kind == "user" {
                Ok(None)
            } else {
                Err(CONFLICT)
            };
        }
        executable(&e)?;
        crate::inbox::materialize(tx, out, &e, &sid, &p)?;
        let user = p.user_message();
        let t = Arc::new(Turn {
            h: e.id,
            sid,
            mid: id("msg"),
            part: id("part"),
            text: p.text,
        });
        if tx.execute(
            "UPDATE sessions SET active=?,updated=max(updated+1,?) WHERE id=? AND active IS NULL",
            params![t.mid, now(), t.sid],
        )? == 0
        {
            return Err(CONFLICT);
        }
        insert_message(tx, &t.sid, &user)?;
        insert_message(
            tx,
            &t.sid,
            &json!({"id":t.mid,"type":"assistant","model":{"id":"echo","providerID":"mock"}}),
        )?;
        tx.execute(
            "INSERT INTO parts VALUES(?,?,0,?,'')",
            params![t.sid, t.mid, t.part],
        )?;
        out.push(event(
            "session.execution.started",
            &t.h,
            &t.sid,
            json!({"userMessageID":p.id}),
        ));
        out.push(t.frame("session.step.started", json!({})));
        out.push(t.text_frame("session.text.started", json!({})));
        Ok(Some(t))
    })
}

async fn echo(g: &Gateway, t: &Arc<Turn>) -> Api<()> {
    let midpoint = t.text.floor_char_boundary(t.text.len() / 2);
    for chunk in ["Echo: ", &t.text[..midpoint], &t.text[midpoint..]]
        .into_iter()
        .filter(|s| !s.is_empty())
    {
        let t = t.clone();
        let chunk = chunk.to_owned();
        g.run(move |c| {
            c.commit(|tx, out| {
                let changed = tx.execute(
                    "UPDATE parts SET text=text||? WHERE session_id=? AND message_id=? AND ordinal=0
                     AND EXISTS (SELECT 1 FROM sessions WHERE id=parts.session_id AND active=parts.message_id)",
                params![chunk, t.sid, t.mid],
            )?;
                if changed == 0 {
                    return Err(MISSING);
                }
                out.push(t.text_frame("session.text.delta", json!({"delta":chunk})));
                Ok(())
            })
        })
        .await?;
    }
    let t = t.clone();
    g.run(move |c| {
        c.commit(|tx, out| {
            let text: String = tx
                .query_row(
                    "SELECT text FROM parts WHERE session_id=? AND message_id=?",
                    params![t.sid, t.mid],
                    |r| r.get(0),
                )
                .optional()?
                .ok_or(MISSING)?;
            out.push(t.text_frame("session.text.ended", json!({"text":text})));
            out.push(t.frame("session.step.streamed", json!({})));
            out.push(t.frame("session.step.ended", json!({})));
            let superseded:bool=tx.query_row("SELECT superseded=active FROM sessions WHERE id=?",[&t.sid],|r|Ok(r.get::<_,Option<bool>>(0)?.unwrap_or(false)))?;
            if superseded{
                tx.execute("UPDATE sessions SET active=NULL,superseded=NULL,updated=max(updated+1,?1),idle=max(updated+1,?1) WHERE id=?2 AND active=?3",params![now(),t.sid,t.mid])?;
                insert_message(tx,&t.sid,&json!({"id":id("msg"),"type":"idle","outcome":"cancelled"}))?;
                out.push(event("session.execution.interrupted",&t.h,&t.sid,json!({"reason":"superseded"})));return Ok(());
            }
            finish(tx, &t, None)?;
            out.push(event(
                "session.execution.succeeded",
                &t.h,
                &t.sid,
                json!({}),
            ));
            Ok(())
        })
    })
    .await
}
fn finish(tx: &rusqlite::Transaction, t: &Turn, error: Option<Value>) -> Api<()> {
    let finished = now();
    let changed = tx.execute(
        "UPDATE sessions SET active=NULL,updated=max(updated+1,?1),idle=max(updated+1,?1)
         WHERE id=?2 AND active=?3",
        params![finished, t.sid, t.mid],
    )?;
    if changed == 0 {
        return Err(MISSING);
    }
    let mut idle = json!({"id":id("msg"),"type":"idle","outcome":"succeeded"});
    if let Some(err) = error {
        tx.execute(
            "UPDATE messages SET body=json_set(body,'$.error',json(?)) WHERE session_id=? AND id=?",
            params![err.to_string(), t.sid, t.mid],
        )?;
        idle["error"] = err;
        idle["outcome"] = json!("failed");
    }
    insert_message(tx, &t.sid, &idle)?;
    Ok(())
}
pub async fn prompt(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Path(sid): Path<String>,
    Json(input): Json<Prompt>,
) -> Api<StatusCode> {
    let entry = g.entry(&scope).await?;
    if input.delivery.is_some() {
        return crate::inbox::enqueue(g, entry, sid, input, None).await;
    }
    dispatch(g, entry, sid, input).await
}
pub async fn dispatch(
    g: Gateway,
    entry: crate::config::Entry,
    sid: String,
    input: Prompt,
) -> Api<StatusCode> {
    let scope = Scope(Some(entry.id.clone()));
    if entry.host.is_some() {
        return crate::acp::routes::prompt(g, entry, sid, input).await;
    }
    // Admission and execution belong to the gateway even if the HTTP caller disconnects.
    let (reply, received) = oneshot::channel();
    tokio::spawn(async move {
        let key = sid.clone();
        let turn = match g.run(move |c| admit(c, scope, sid, input)).await {
            Ok(t) => {
                let _ = reply.send(Ok(StatusCode::NO_CONTENT));
                t
            }
            Err(e) => {
                let _ = reply.send(Err(e));
                return;
            }
        };
        if let Some(t) = turn
            && let Err(fault) = echo(&g, &t).await
            && fault.0 != StatusCode::NOT_FOUND
        {
            tracing::error!("mock turn failed");
            let _=g.run(move|c|c.commit(|tx,out|{
                finish(tx,&t,Some(json!({"type":"error","message":"LiNEBREAK could not complete the mock turn."})))?;
                out.push(t.frame("session.step.failed",json!({})));
                out.push(event("session.execution.failed",&t.h,&t.sid,json!({})));Ok(())
            })).await;
        }
        crate::inbox::kick(g, key);
    });
    received.await.map_err(|_| INTERNAL)?
}
