mod form;
use super::*;
use crate::{http::Scope, sessions::Output};
use axum::{
    Extension, Json, Router,
    extract::{Path, Query, State},
    routing::{get, post},
};
use rusqlite::OptionalExtension;
use serde::Deserialize;
use tokio::sync::oneshot;
pub type Waiters = HashMap<(u64, String), oneshot::Sender<Value>>;
const INVALID: Fault = Fault(StatusCode::UNPROCESSABLE_ENTITY, "InvalidReply");

fn permission(p: &Value, directory: &std::path::Path) -> Api<Value> {
    let tool = &p["toolCall"];
    let opts = p["options"]
        .as_array()
        .filter(|o| !o.is_empty())
        .ok_or(BAD)?;
    let mut ids = HashSet::new();
    let mut choices = vec![];
    let mut save = vec![];
    for opt in opts {
        let id = opt["optionId"]
            .as_str()
            .filter(|s| !s.is_empty())
            .ok_or(BAD)?;
        let name = opt["name"].as_str().ok_or(BAD)?;
        if !ids.insert(id)
            || !matches!(
                opt["kind"].as_str(),
                Some("allow_once" | "allow_always" | "reject_once" | "reject_always")
            )
        {
            return Err(BAD);
        }
        if opt["kind"] == "allow_always" {
            save.push(name);
        }
        choices.push(json!({"optionID":id,"name":name,"kind":opt["kind"]}));
    }
    let action = match tool["kind"].as_str().unwrap_or("tool") {
        "execute" => "shell",
        "fetch" => "webfetch",
        k => k,
    };
    let mut resources = vec![];
    for path in tool["locations"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|l| l["path"].as_str())
    {
        resources.push(directory.join(path).to_string_lossy().into_owned());
    }
    for k in ["command", "path", "filePath", "url", "resource"] {
        if let Some(s) = tool["rawInput"][k].as_str()
            && !resources.iter().any(|r| r == s)
        {
            resources.push(s.into());
        }
    }
    let mut body =
        json!({"action":action,"resources":resources,"metadata":{"permissionOptions":choices}});
    if !save.is_empty() {
        body["save"] = json!(save);
    }
    let mut files = vec![];
    for d in tool["content"]
        .as_array()
        .into_iter()
        .flatten()
        .filter(|x| x["type"] == "diff")
    {
        let path = d["path"].as_str().ok_or(BAD)?;
        files.push(json!({"file":path,"patch":super::unified_diff(path,d["oldText"].as_str().unwrap_or(""),d["newText"].as_str().ok_or(BAD)?)}));
    }
    if !files.is_empty() {
        body["metadata"]["files"] = json!(files);
    }
    Ok(body)
}
pub fn ask(
    c: &mut Core,
    generation: u64,
    rpc: Value,
    p: Value,
    is_permission: bool,
    (e, location, global): (Entry, Option<PathBuf>, bool),
) -> Api<oneshot::Receiver<Value>> {
    current(c, &e)?;
    if c.bindings.get(&generation).is_some_and(|b| b.cancelling) {
        let (tx, rx) = oneshot::channel();
        let _ = tx.send(cancelled(if is_permission { "permission" } else { "form" }));
        return Ok(rx);
    }
    let sid = if global && !is_permission && p.get("sessionId").is_none() {
        "global".into()
    } else {
        let b = c.bindings.get(&generation).ok_or(BAD)?;
        if p.get("requestId").is_some()
            || b.native.as_deref() != Some(p["sessionId"].as_str().ok_or(BAD)?)
            || !matches!(b.stage, Stage::Live(_))
        {
            return Err(BAD);
        }
        b.sid.clone()
    };
    let dir = if sid == "global" {
        location
            .and_then(|p| e.directory(p.to_str()?))
            .ok_or(LOCATION)?
    } else {
        c.db.query_row("SELECT directory FROM sessions WHERE id=?", [&sid], |r| {
            r.get::<_, String>(0)
        })?
        .into()
    };
    let kind = if is_permission { "permission" } else { "form" };
    let id = id(if is_permission { "perm" } else { "form" });
    let key = (generation, rpc.to_string());
    if c.waiters.contains_key(&key) {
        return Err(BAD);
    }
    let mut body = if is_permission {
        let call = p["toolCall"]["toolCallId"].as_str().ok_or(BAD)?;
        let mut body = permission(&p, &dir)?;
        let find = |c: &Core| match &c.bindings.get(&generation)?.stage {
            Stage::Live(proj) => proj
                .rows
                .iter()
                .find(|r| {
                    r.body["content"]
                        .as_array()
                        .is_some_and(|a| a.iter().any(|t| t["type"] == "tool" && t["id"] == call))
                })
                .map(|r| r.body["id"].clone()),
            _ => None,
        };
        if find(c).is_none() {
            let mut u = p["toolCall"].clone();
            u["sessionUpdate"] = json!("tool_call");
            notification(
                c,
                generation,
                json!({"sessionId":p["sessionId"],"update":u}),
            )?;
        }
        body["source"] = json!({"messageID":find(c).ok_or(BAD)?,"id":call});
        body
    } else {
        json!({"title":p["message"].as_str().ok_or(BAD)?,"fields":form::fields(&p,&e.name,e.id=="opencode")?,"metadata":{"kind":"question","server":e.name}})
    };
    body["id"] = json!(id);
    body["sessionID"] = json!(sid);
    if sid == "global" {
        body["location"] = json!({"directory":dir});
    }
    let (tx, rx) = oneshot::channel();
    c.waiters.insert(key.clone(), tx);
    let result = c.commit(|db, out| {
        db.execute(
            "INSERT INTO requests VALUES(?,?,?,?,?,?,?,?,?,?)",
            params![
                id,
                e.id,
                sid,
                dir.to_str(),
                generation as i64,
                key.1,
                kind,
                body.to_string(),
                p.to_string(),
                r#"{"status":"pending"}"#
            ],
        )?;
        out.push(event(
            if is_permission {
                "permission.asked"
            } else {
                "form.created"
            },
            &e.id,
            &sid,
            json!({"id":id,"location":{"directory":dir}}),
        ));
        Ok(())
    });
    if result.is_err() {
        c.waiters.remove(&key);
    }
    result.map(|_| rx)
}
fn decision(schema: &Value, body: &Value) -> Api<Value> {
    let opts = schema["options"].as_array().ok_or(INTERNAL)?;
    let decision = body["decision"].as_str().ok_or(INVALID)?;
    let kind = match decision {
        "once" => "allow_once",
        "always" => "allow_always",
        "reject" => "reject_once",
        _ => return Err(INVALID),
    };
    let choice = if let Some(id) = body.get("optionID") {
        opts.iter()
            .find(|o| {
                o["optionId"] == *id
                    && (o["kind"] == kind || decision == "reject" && o["kind"] == "reject_always")
            })
            .ok_or(INVALID)?
    } else {
        let mut candidates = opts.iter().filter(|o| o["kind"] == kind);
        match (candidates.next(), candidates.next()) {
            (Some(o), None) => o,
            (None, None) if decision == "reject" => return Ok(cancelled("permission")),
            _ => return Err(INVALID),
        }
    };
    Ok(json!({"outcome":{"outcome":"selected","optionId":choice["optionId"]}}))
}
fn cancelled(kind: &str) -> Value {
    if kind == "permission" {
        json!({"outcome":{"outcome":"cancelled"}})
    } else {
        json!({"action":"cancel"})
    }
}
struct RequestRow {
    h: String,
    sid: String,
    dir: String,
    kind: String,
    gen_id: u64,
    rpc: String,
    schema: Value,
    state: Value,
}
fn row(c: &Core, id: &str) -> Api<RequestRow> {
    let (h,sid,dir,kind,gen_id,rpc,schema,state)=c.db.query_row("SELECT harness,sid,directory,kind,generation,rpc,schema_json,state FROM requests WHERE id=?",[id],|r|Ok((r.get(0)?,r.get(1)?,r.get(2)?,r.get(3)?,r.get::<_,i64>(4)? as u64,r.get(5)?,r.get::<_,String>(6)?,r.get::<_,String>(7)?))).optional()?.ok_or(MISSING)?;
    Ok(RequestRow {
        h,
        sid,
        dir,
        kind,
        gen_id,
        rpc,
        schema: serde_json::from_str(&schema)?,
        state: serde_json::from_str(&state)?,
    })
}
fn settle(
    c: &mut Core,
    id: &str,
    r: RequestRow,
    state: Value,
    result: Value,
    follow_up: Option<(String, bool)>,
) -> Api<bool> {
    let key = (r.gen_id, r.rpc);
    let entry = if follow_up.is_some() {
        Some(c.scope(Some(&r.h))?)
    } else {
        None
    };
    let mut enqueued = false;
    c.commit(|db, out| {
        if db.execute(
            "UPDATE requests SET state=? WHERE id=? AND json_extract(state,'$.status')='pending'",
            params![state.to_string(), id],
        )? != 1
        {
            return Err(CONFLICT);
        }
        let kind = match r.kind.as_str() {
            "permission" => "permission.replied",
            _ if state["status"] == "answered" => "form.replied",
            _ => "form.cancelled",
        };
        out.push(event(
            kind,
            &r.h,
            &r.sid,
            json!({"id":id,"location":{"directory":r.dir}}),
        ));
        if let (Some((text, cancel_turn)), Some(e)) = (follow_up.as_ref(), entry.as_ref()) {
            enqueued = crate::inbox::enqueue_followup(db, out, e, &r.sid, text.clone())?;
            if enqueued && *cancel_turn {
                db.execute(
                    "UPDATE sessions SET superseded=active WHERE id=? AND active IS NOT NULL",
                    [&r.sid],
                )?;
            }
        }
        Ok(())
    })?;
    if let Some(tx) = c.waiters.remove(&key) {
        let _ = tx.send(result);
    }
    Ok(enqueued)
}
pub fn cancel(c: &mut Core, generation: u64) -> Api<()> {
    let ids=c.db.prepare("SELECT id FROM requests WHERE generation=? AND json_extract(state,'$.status')='pending'")?.query_map([generation as i64],|r|r.get::<_,String>(0))?.collect::<rusqlite::Result<Vec<_>>>()?;
    for id in ids {
        let r = row(c, &id)?;
        let result = cancelled(&r.kind);
        settle(c, &id, r, json!({"status":"cancelled"}), result, None)?;
    }
    Ok(())
}
pub fn recover(c: &mut Core) -> Api<()> {
    let generations=c.db.prepare("SELECT DISTINCT generation FROM requests WHERE json_extract(state,'$.status')='pending'")?.query_map([],|r|r.get::<_,i64>(0))?.collect::<rusqlite::Result<Vec<_>>>()?;
    for generation in generations {
        cancel(c, generation as u64)?;
    }
    Ok(())
}
#[derive(Deserialize)]
struct Location {
    #[serde(rename = "location[directory]")]
    directory: Option<String>,
    message: Option<String>,
}
fn directory(e: &Entry, q: &Location) -> Api<Option<PathBuf>> {
    q.directory
        .as_ref()
        .map(|d| e.directory(d).ok_or(LOCATION))
        .transpose()
}
async fn list(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Query(q): Query<Location>,
    uri: axum::http::Uri,
) -> Output {
    g.run(move|c|{
        let e=c.scope(scope.0.as_deref())?;let dir=directory(&e,&q)?;
        let kind=if uri.path().ends_with("/form"){"form"}else{"permission"};
        let mut out=vec![];let mut stmt=c.db.prepare("SELECT directory,body FROM requests WHERE harness=? AND kind=? AND json_extract(state,'$.status')='pending' ORDER BY rowid")?;
        for r in stmt.query_map(params![e.id,kind],|r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?)))?{let (d,json)=r?;if e.directory(&d).is_some_and(|p|dir.as_ref().is_none_or(|v|v==&p)){out.push(serde_json::from_str::<Value>(&json)?);}}
        Ok(Json(json!({"data":out})))
    }).await
}
fn checked(
    c: &Core,
    scope: Scope,
    sid: &str,
    id: &str,
    q: &Location,
    kind: &str,
) -> Api<RequestRow> {
    let e = c.scope(scope.0.as_deref())?;
    let dir = directory(&e, q)?;
    if sid != "global" {
        crate::sessions::owned(&c.db, &e, sid)?;
    }
    let r = row(c, id)?;
    if r.h != e.id
        || r.sid != sid
        || r.kind != kind
        || e.directory(&r.dir).is_none()
        || dir.is_some_and(|p| p != std::path::Path::new(&r.dir))
    {
        return Err(MISSING);
    }
    Ok(r)
}
async fn detail(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Path((sid, id)): Path<(String, String)>,
    Query(q): Query<Location>,
) -> Output {
    g.run(move |c| {
        Ok(Json(
            json!({"data":{"state":checked(c,scope,&sid,&id,&q,"form")?.state}}),
        ))
    })
    .await
}
async fn reply(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Path((sid, id)): Path<(String, String)>,
    Query(q): Query<Location>,
    uri: axum::http::Uri,
    body: Option<Json<Value>>,
) -> Api<StatusCode> {
    let permission = uri.path().contains("/permission/");
    let dismiss = !uri.path().ends_with("/reply");
    let sid_for_kick = sid.clone();
    let enqueued = g
        .run(move |c| {
            let r = checked(
                c,
                scope,
                &sid,
                &id,
                &q,
                if permission { "permission" } else { "form" },
            )?;
            if r.state["status"] != "pending" {
                return Err(CONFLICT);
            }
            let b = body.map(|j| j.0).unwrap_or_default();
            let result = if dismiss {
                cancelled("form")
            } else if permission {
                decision(&r.schema, &b)?
            } else {
                form::validate(&r.schema, &b["answer"], r.h == "opencode")?
            };
            let cancel_turn = permission && result["outcome"]["outcome"] == "cancelled";
            let generation = r.gen_id;
            let mut state = json!({"status":if dismiss||cancel_turn{"cancelled"}else{"answered"}});
            let message = q.message.as_deref().or(b["message"].as_str());
            if let Some(message) = message {
                state["message"] = json!(message);
            }
            if !dismiss {
                if permission {
                    state["decision"] = b["decision"].clone();
                } else {
                    state["answer"] = b["answer"].clone();
                }
            }
            let follow_up =
                if permission && !dismiss && b["decision"] == "reject" && sid != "global" {
                    message
                        .map(str::trim)
                        .filter(|s| !s.is_empty())
                        .map(|s| (s.to_owned(), cancel_turn))
                } else {
                    None
                };
            let enqueued = settle(c, &id, r, state, result, follow_up)?;
            if cancel_turn
                && let Some(b) = c.bindings.get_mut(&generation)
                && let Some(w) = host(&b.entry)?.worker(&b.sid)
            {
                w.notify("session/cancel", json!({"sessionId":b.native}))?;
                b.cancelling = true;
                cancel(c, generation)?;
            }
            Ok(enqueued)
        })
        .await?;
    if enqueued {
        crate::inbox::kick(g, sid_for_kick);
    }
    Ok(StatusCode::NO_CONTENT)
}
pub fn routes() -> Router<Gateway> {
    Router::new()
        .route("/api/permission/request", get(list))
        .route("/api/form", get(list))
        .route("/api/session/{sid}/permission/{id}/reply", post(reply))
        .route("/api/session/{sid}/form/{id}", get(detail).delete(reply))
        .route("/api/session/{sid}/form/{id}/reply", post(reply))
}
