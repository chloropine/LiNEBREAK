use super::*;
use crate::{
    http::Scope,
    mock::Prompt,
    sessions::{Create, Output, owned},
};
use axum::{
    Extension, Json,
    extract::{Path, State},
};
use rusqlite::OptionalExtension;

pub async fn create(g: Gateway, e: Entry, input: Create) -> Output {
    // A disconnected HTTP caller must not abandon an in-flight native creation.
    tokio::spawn(create_native(g, e, input))
        .await
        .map_err(|_| INTERNAL)?
}

async fn create_native(g: Gateway, e: Entry, input: Create) -> Output {
    let _projects = g.project_gate.lock().await;
    let h = host(&e)?;
    let _guard = h.gate.lock().await;
    let sid = input.id.unwrap_or_else(|| id("ses"));
    if !sid
        .strip_prefix("ses_")
        .is_some_and(crate::config::identifier)
    {
        return Err(BAD);
    }
    let key = sid.clone();
    let entry = e.clone();
    let (dir, existing) = g
        .run(move |c| {
            current(c, &entry)?;
            let directory = entry.directory(&input.location.directory);
            let existing: Option<(String, String)> =
                c.db.query_row(
                    "SELECT harness_id,directory FROM sessions WHERE id=?",
                    [&key],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )
                .optional()?;
            if let Some((owner, cwd)) = existing {
                if owner != entry.id || directory.as_deref() != Some(std::path::Path::new(&cwd)) {
                    return Err(CONFLICT);
                }
                return Ok((cwd, Some(owned(&c.db, &entry, &key)?)));
            }
            if crate::sessions::deleted_project_session(&c.db, &key)? {
                return Err(CONFLICT);
            }
            let dir = directory
                .and_then(|p| p.into_os_string().into_string().ok())
                .ok_or(LOCATION)?;
            Ok((dir, None))
        })
        .await?;
    if let Some(s) = existing {
        return Ok(Json(json!({"data":s})));
    }
    let (w, caps) = h.worker_for(&g, Some(std::path::Path::new(&dir))).await?;
    bind(&g, &w, e.clone(), sid.clone(), None).await?;
    let key = sid.clone();
    let owner = e.id.clone();
    let cwd = dir.clone();
    g.run(move|c|{
        let reserved=c.db.execute(
            "INSERT INTO admissions SELECT ?1,?2,?3 WHERE NOT EXISTS(SELECT 1 FROM sessions WHERE id=?1)
             ON CONFLICT DO NOTHING",params![key,owner,cwd],
        )?;
        if reserved==0{return Err(CONFLICT);}Ok(())
    }).await?;

    let result = match w
        .setup(
            "session/new",
            workspace::setup_params(&caps, json!({"cwd":dir,"mcpServers":[]})),
        )
        .await
    {
        Ok(r) => r,
        Err(f) => {
            if !matches!(f, Failure::Lost) {
                let key = sid.clone();
                g.run(move |c| {
                    c.db.execute("DELETE FROM admissions WHERE id=?", [key])?;
                    Ok(())
                })
                .await?;
            }
            if matches!(f, Failure::Auth | Failure::Lost) {
                h.failure(f.fault());
            }
            return Err(f.fault());
        }
    };
    let native = result["sessionId"]
        .as_str()
        .filter(|s| !s.is_empty())
        .ok_or(UNAVAILABLE)?
        .to_owned();
    let entry = e.clone();
    let key = sid.clone();
    let generation = w.generation();
    let session=g.run(move|c|{
        current(c,&entry)?;
        c.commit(|tx,_|{
            let project=crate::projects::register(tx,&entry.id,&dir)?;
            tx.execute(
                "INSERT INTO sessions(id,harness_id,project_id,directory,title,created,updated,native,history,gateway_created)
                 VALUES(?,?,?,?,'New session',?5,?5,?,1,1)",
                params![key,entry.id,project,dir,now(),native],
            )?;
            tx.execute("DELETE FROM admissions WHERE id=?",[&key])?;
            Ok(())
        })?;
        complete_setup(c,generation,&native,&result,false)?;
        c.commit(|tx,out|{
            out.push(event("session.created",&entry.id,&key,json!({})));
            owned(tx,&entry,&key)
        })
    }).await?;
    h.remember(&sid, w)?;
    Ok(Json(json!({"data":session})))
}
async fn writable_worker(g: &Gateway, e: &Entry, sid: &str) -> Api<Worker> {
    let key = sid.to_owned();
    let entry = e.clone();
    g.run(move |c| {
        let session = owned(&c.db, &entry, &key)?;
        if session["readOnly"] == true {
            return Err(READ_ONLY);
        }
        if host(&entry)?.health.read().unwrap().status == "auth_required" {
            return Err(AUTH_REQUIRED);
        }
        Ok(())
    })
    .await?;
    attach(g, e, sid).await
}
pub async fn prompt(g: Gateway, e: Entry, sid: String, p: Prompt) -> Api<StatusCode> {
    if p.id.is_empty() {
        return Err(BAD);
    }
    let key = sid.clone();
    let mid = p.id.clone();
    let entry = e.clone();
    if g.run(move|c|{
        owned(&c.db,&entry,&key)?;
        Ok(c.db.query_row("SELECT EXISTS(SELECT 1 FROM messages WHERE session_id=? AND id=? AND json_extract(body,'$.type')='user')",params![key,mid],|r|r.get::<_,bool>(0))?)
    }).await?{return Ok(StatusCode::NO_CONTENT);}
    let w = writable_worker(&g, &e, &sid).await?;
    let generation = w.generation();
    let (ack, rx) = tokio::sync::oneshot::channel();
    tokio::spawn(async move {
        let key = sid.clone();
        let worker = w.clone();
        let dispatch=g.run(move|c|{
            c.require_service_ready()?;
            current(c,&e)?;
            let native=history::native(&c.db,&sid)?.0;
            let input=attachments::prepare(c,&e,worker.capabilities()?,&p)?;
            if !c.bindings.contains_key(&generation){return Err(UNAVAILABLE);}
            let run=id("run");
            let admitted=c.commit(|tx,out|{
                owned(tx,&e,&sid)?;
                let existing:Option<String>=tx.query_row("SELECT json_extract(body,'$.type') FROM messages WHERE session_id=? AND id=?",params![sid,p.id],|r|r.get(0)).optional()?;
                if let Some(kind)=existing{return if kind=="user"{Ok(false)}else{Err(CONFLICT)};}
                if tx.execute("UPDATE sessions SET active=?,updated=max(updated+1,?) WHERE id=? AND active IS NULL",params![run,now(),sid])?==0{return Err(CONFLICT);}
                crate::inbox::materialize(tx,out,&e,&sid,&p)?;
                input.persist(tx,&e.id)?;
                insert_message(tx,&sid,&input.user)?;
                out.push(event("session.execution.started",&e.id,&sid,json!({"userMessageID":p.id})));Ok(true)
            })?;
            if !admitted{return Ok(None);}
            let binding=c.bindings.get_mut(&generation).unwrap();binding.cancelling=false;binding.stage=Stage::Live(Box::new(Projection::live(input.user,run)));
            Ok(Some(worker.request("session/prompt",json!({"sessionId":native,"prompt":input.blocks}))))
        }).await;
        let reply = match dispatch {
            Ok(reply) => {
                let _ = ack.send(Ok(StatusCode::NO_CONTENT));
                reply
            }
            Err(f) => {
                let _ = ack.send(Err(f));
                return;
            }
        };
        if let Some(r) = reply {
            let result = match r {
                Ok(rx) => rx.await.unwrap_or(Err(Failure::Lost)),
                Err(f) => Err(f),
            };
            if g.run(move |c| settle(c, generation, result, w.alive()))
                .await
                .is_err()
            {
                tracing::error!(generation, "Could not settle ACP turn");
            }
            crate::inbox::kick(g, key);
        }
    });
    rx.await.map_err(|_| INTERNAL)?
}
fn settle(c: &mut Core, generation: u64, result: Result<Value, Failure>, alive: bool) -> Api<()> {
    bridge::cancel(c, generation)?;
    let Some(mut b) = c.bindings.remove(&generation) else {
        return Ok(());
    };
    let Stage::Live(mut p) = std::mem::replace(&mut b.stage, Stage::Idle) else {
        return Ok(());
    };
    let reason = result.as_ref().ok().and_then(|r| r["stopReason"].as_str());
    let (outcome, kind) = match reason {
        Some("end_turn") => ("succeeded", "session.execution.succeeded"),
        Some("cancelled") => ("cancelled", "session.execution.interrupted"),
        _ => ("failed", "session.execution.failed"),
    };
    c.commit(|tx,out|{
        let superseded=tx.query_row("SELECT superseded IS NOT NULL FROM sessions WHERE id=?",[&b.sid],|r|r.get::<_,bool>(0)).optional()?.unwrap_or(false);
        let changed=tx.execute("UPDATE sessions SET superseded=NULL,active=NULL,updated=max(updated+1,?1),idle=max(updated+1,?1) WHERE id=?2 AND active=?3",params![now(),b.sid,p.run])?;
        if changed==0{return Ok(());}
        let mut frames=vec![];p.close(&mut frames,outcome=="failed");
        if let Ok(result) = &result {
            let catalog = catalog::for_session(tx, &b.sid)?;
            p.usage(result, &catalog, &b.entry.id);
            p.persist_dirty(tx, &b.sid)?;
            if !p.reported_cost {
                catalog::record_turn_cost(tx, &b.sid, result)?;
            }
        }
        let mut idle=json!({"type":"idle","id":id("msg"),"outcome":outcome});
        if outcome=="failed"{
            let err=json!({"type":match reason{Some("max_tokens")=>"max_tokens",Some("max_turn_requests")=>"max_turn_requests",Some("refusal")=>"refusal",_=>"agent_error"},"message":"The ACP agent could not complete the turn."});
            if let Some(i)=p.rows.iter().rposition(|r|r.body["type"]=="assistant"){p.rows[i].body["error"]=err.clone();p.dirty=Some(i);p.persist_dirty(tx,&b.sid)?;}
            idle["error"]=err;
        }
        insert_message(tx,&b.sid,&idle)?;publish(frames,&b.entry,&b.sid,out);out.push(event(kind,&b.entry.id,&b.sid,if superseded && outcome=="cancelled"{json!({"reason":"superseded"})}else{json!({})}));Ok(())
    })?;
    if matches!(result, Err(Failure::Auth)) {
        host(&b.entry)?.failure(AUTH_REQUIRED);
    }
    if matches!(result, Err(Failure::Lost)) {
        host(&b.entry)?.failure(UNAVAILABLE);
    }
    if matches!(result, Err(Failure::Busy)) {
        c.db.execute("UPDATE sessions SET read_only=1 WHERE id=?", [&b.sid])?;
        host(&b.entry)?.forget(&b.sid);
    } else if alive {
        c.bindings.insert(generation, b);
    }
    Ok(())
}
pub async fn interrupt(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Path(sid): Path<String>,
) -> Output {
    let e = g.entry(&scope).await?;
    g.run(move |c| {
        owned(&c.db, &e, &sid)?;
        let active = c.db.query_row(
            "SELECT active IS NOT NULL FROM sessions WHERE id=?",
            [&sid],
            |r| r.get::<_, bool>(0),
        )?;
        if active {
            // Resolve and send while ownership is still locked. A completing
            // turn cannot transfer this cancellation to a later prompt.
            let worker = host(&e)?.worker(&sid).ok_or(UNAVAILABLE)?;
            let binding = c
                .bindings
                .get_mut(&worker.generation())
                .ok_or(UNAVAILABLE)?;
            if !matches!(binding.stage, Stage::Live(_)) {
                return Err(CONFLICT);
            }
            worker.notify("session/cancel", json!({"sessionId":binding.native}))?;
            binding.cancelling = true;
            bridge::cancel(c, worker.generation())?;
        }
        Ok(Json(json!({"interrupted":active})))
    })
    .await
}
pub async fn select(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Path(sid): Path<String>,
    uri: axum::http::Uri,
    Json(body): Json<Value>,
) -> Api<StatusCode> {
    let e = g.entry(&scope).await?;
    let w = writable_worker(&g, &e, &sid).await?;
    let _guard = host(&e)?.gate.lock().await;
    let key = sid.clone();
    let (native, c) = g
        .run(move |c| {
            Ok((
                history::native(&c.db, &key)?.0,
                catalog::for_session(&c.db, &key)?,
            ))
        })
        .await?;
    if uri.path().ends_with("/agent") {
        let value = body["agent"].as_str().ok_or(BAD)?;
        if !catalog::choices(&c, "mode")
            .iter()
            .any(|(id, _)| id == value)
        {
            return Err(UNSUPPORTED);
        }
        let update = if let Some(option) = catalog::option(&c, "mode") {
            config_update(&w, &native, option, value).await?
        } else {
            w.setup(
                "session/set_mode",
                json!({"sessionId":native,"modeId":value}),
            )
            .await
            .map_err(Failure::fault)?;
            json!({"sessionUpdate":"current_mode_update","currentModeId":value})
        };
        confirm_selection(&g, &w, &native, update).await?;
    } else {
        let model = &body["model"];
        let value = model["id"].as_str().ok_or(BAD)?;
        if model["providerID"] != catalog::model_ref(&e.id, value)["providerID"] {
            return Err(UNSUPPORTED);
        }
        choose_model(&g, &w, &sid, &native, c, model).await?;
    }
    Ok(StatusCode::NO_CONTENT)
}

async fn config_update(w: &Worker, native: &str, option: &Value, value: &str) -> Api<Value> {
    let config_id = option["id"].as_str().ok_or(UNSUPPORTED)?;
    let result = w
        .setup(
            "session/set_config_option",
            json!({"sessionId":native,"configId":config_id,"value":value}),
        )
        .await
        .map_err(Failure::fault)?;
    Ok(json!({"sessionUpdate":"config_option_update",
        "configOptions":result["configOptions"].as_array().ok_or(UNAVAILABLE)?}))
}

pub(super) async fn model_update(w: &Worker, native: &str, c: &Value, value: &str) -> Api<Value> {
    if let Some(option) = catalog::option(c, "model") {
        config_update(w, native, option, value).await
    } else {
        let result = w
            .setup(
                "session/set_model",
                json!({"sessionId":native,"modelId":value}),
            )
            .await
            .map_err(Failure::fault)?;
        Ok(if let Some(options) = result["configOptions"].as_array() {
            json!({"sessionUpdate":"config_option_update","configOptions":options})
        } else {
            json!({"sessionUpdate":"legacy_model_selection","modelId":value})
        })
    }
}

async fn confirm_selection(g: &Gateway, w: &Worker, native: &str, update: Value) -> Api<()> {
    let generation = w.generation();
    let params = json!({"sessionId":native,"update":update});
    g.run(move |c| {
        if !c.bindings.contains_key(&generation) {
            return Err(UNAVAILABLE);
        }
        notification(c, generation, params)
    })
    .await
}

pub(super) async fn choose_model(
    g: &Gateway,
    w: &Worker,
    sid: &str,
    native: &str,
    mut c: Value,
    model: &Value,
) -> Api<()> {
    let value = model["id"].as_str().ok_or(BAD)?;
    let variant = match model.get("variant") {
        None | Some(Value::Null) => None,
        Some(value) => Some(value.as_str().filter(|v| !v.is_empty()).ok_or(BAD)?),
    };
    if !catalog::choices(&c, "model")
        .iter()
        .any(|(id, _)| id == value)
    {
        return Err(UNSUPPORTED);
    }
    let previous = catalog::selected_model(&c, "");
    if variant.is_none() || previous.as_ref().and_then(|m| m["id"].as_str()) != Some(value) {
        let update = model_update(w, native, &c, value).await?;
        confirm_selection(g, w, native, update).await?;
        let key = sid.to_owned();
        c = g
            .run(move |core| catalog::for_session(&core.db, &key))
            .await?;
    }
    if let Some(variant) = variant {
        let option = catalog::effort_option(&c)
            .filter(|option| catalog::supports_variant(option, variant))
            .ok_or(UNSUPPORTED)?;
        let update = config_update(w, native, option, variant).await?;
        confirm_selection(g, w, native, update).await?;
    }
    Ok(())
}

pub async fn command(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Path(sid): Path<String>,
    Json(mut body): Json<Value>,
) -> Api<StatusCode> {
    let e = g.entry(&scope).await?;
    let name = body["name"]
        .as_str()
        .map(|s| s.strip_prefix('/').unwrap_or(s))
        .filter(|s| !s.is_empty() && !s.starts_with('/') && !s.chars().any(char::is_whitespace))
        .ok_or(BAD)?
        .to_owned();
    let text = body["text"].as_str().ok_or(BAD)?;
    let local = super::commands::informational(&e.id, &name, text);
    body["text"] = json!(if text.is_empty() {
        format!("/{name}")
    } else {
        format!("/{name} {text}")
    });
    if body.get("id").is_none() {
        body["id"] = json!(id("msg"));
    }
    let mut p: Prompt = serde_json::from_value(body).map_err(|_| BAD)?;
    if p.id.is_empty()
        || p.delivery
            .as_deref()
            .is_some_and(|d| !matches!(d, "queue" | "steer"))
    {
        return Err(BAD);
    }
    if let Some(command) = local {
        if let Some(status) = super::commands::respond_if_local(
            g.clone(),
            e.clone(),
            sid.clone(),
            p.id.clone(),
            command,
        )
        .await?
        {
            return Ok(status);
        }
    } else {
        writable_worker(&g, &e, &sid).await?;
        let entry = e.clone();
        let key = sid.clone();
        let advertised = name.clone();
        g.run(move |c| {
            let session = owned(&c.db, &entry, &key)?;
            super::commands::require_advertised(&c.db, &entry, &key, &session, &advertised)
        })
        .await?;
    }
    p.delivery = Some("queue".into());
    crate::inbox::enqueue(g, e, sid, p, Some(name)).await
}

pub async fn unsupported(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Path(sid): Path<String>,
) -> Api<StatusCode> {
    let e = g.entry(&scope).await?;
    g.run(move |c| {
        let session = owned(&c.db, &e, &sid)?;
        if session["readOnly"] == true {
            return Err(READ_ONLY);
        }
        if let Some(h) = &e.host {
            match h.health.read().unwrap().status {
                "unavailable" => return Err(UNAVAILABLE),
                "auth_required" => return Err(AUTH_REQUIRED),
                _ => (),
            }
        }
        Err(UNSUPPORTED)
    })
    .await
}

pub async fn validate_prompt(g: &Gateway, e: &Entry, sid: &str, p: &Prompt) -> Api<()> {
    let w = writable_worker(g, e, sid).await?;
    let entry = e.clone();
    let prompt = p.clone();
    g.run(move |c| {
        current(c, &entry)?;
        attachments::prepare(c, &entry, w.capabilities()?, &prompt)?;
        Ok(())
    })
    .await
}
pub fn supersede(c: &mut Core, e: &Entry, sid: &str) -> Api<()> {
    if let Some(h) = &e.host {
        let w = h.worker(sid).ok_or(UNAVAILABLE)?;
        let b = c.bindings.get_mut(&w.generation()).ok_or(UNAVAILABLE)?;
        w.notify("session/cancel", json!({"sessionId":b.native}))?;
        b.cancelling = true;
        bridge::cancel(c, w.generation())?;
    }
    Ok(())
}
pub struct Steering {
    pub rx: tokio::sync::oneshot::Receiver<Result<Value, Failure>>,
    pub user: Value,
}
pub fn steering_worker(c: &Core, e: &Entry, sid: &str) -> Option<Worker> {
    e.host
        .as_ref()?
        .worker(sid)
        .filter(|w| {
            !c.bindings
                .get(&w.generation())
                .is_some_and(|b| b.cancelling)
        })
        .filter(|w| w.capabilities().is_ok_and(|v| feature(v, "steer")))
}
pub fn steer(c: &mut Core, w: &Worker, e: &Entry, p: &Prompt) -> Api<Steering> {
    let input = attachments::prepare(c, e, w.capabilities()?, p)?;
    c.commit(|tx, _| input.persist(tx, &e.id))?;
    let b = c.bindings.get_mut(&w.generation()).ok_or(UNAVAILABLE)?;
    let Stage::Live(projection) = &mut b.stage else {
        return Err(CONFLICT);
    };
    let rx = w
        .request(
            "session/steer",
            json!({"sessionId":b.native,"prompt":input.blocks}),
        )
        .map_err(Failure::fault)?;
    projection.steering_input(input.user.clone());
    Ok(Steering {
        rx,
        user: input.user,
    })
}
pub async fn confirm_steer(
    g: &Gateway,
    e: &Entry,
    sid: &str,
    p: &Prompt,
    user: Value,
) -> Api<StatusCode> {
    let e = e.clone();
    let sid = sid.to_owned();
    let mut p = p.clone();
    p.dispatched = true;
    g.run(move |c| {
        c.commit(|tx, out| {
            crate::inbox::materialize(tx, out, &e, &sid, &p)?;
            // Some agents echo the steering input before acknowledging its RPC.
            tx.execute("INSERT INTO messages(session_id,id,body) VALUES(?,?,?) ON CONFLICT(session_id,id) DO NOTHING",params![sid,user["id"].as_str(),user.to_string()])?;
            Ok(StatusCode::NO_CONTENT)
        })
    })
    .await
}
