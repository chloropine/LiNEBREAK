use crate::{
    http::{Principal, Scope},
    sessions::{Output, owned},
    store::*,
};
use aes_gcm::{
    Aes256Gcm, KeyInit,
    aead::{Aead, Payload},
};
use axum::{
    Extension, Json, Router,
    extract::{Path, State},
    http::{Method, StatusCode},
    routing::{get, put},
};
use base64::{Engine, engine::general_purpose::STANDARD};
use hkdf::Hkdf;
use p256::{
    PublicKey, SecretKey,
    ecdh::diffie_hellman,
    elliptic_curve::{Generate, sec1::ToSec1Point},
};
use rand::{RngCore, rngs::OsRng};
use rusqlite::{Connection, OptionalExtension, Transaction, params};
use serde_json::{Value, json};
use sha2::Sha256;
use std::time::Duration;
use url::Url;

const CONTEXT: &str = "LiNEBREAK mobile notifications v2";
const BOX_BYTES: usize = 2700;
const GCM_OVERHEAD: usize = 12 + 16; // nonce and authentication tag
const TURN_EXCERPT_CHARS: usize = 300;

fn json_text_bytes(ch: char) -> usize {
    match ch {
        '"' | '\\' | '\n' | '\r' | '\t' | '\u{8}' | '\u{c}' => 2,
        '\u{0}'..='\u{1f}' => 6,
        _ => ch.len_utf8(),
    }
}

fn clipped(text: &str, chars: usize, bytes: usize) -> String {
    fn end(text: &str, chars: usize, mut bytes: usize) -> usize {
        for (index, (start, ch)) in text.char_indices().enumerate() {
            let encoded = json_text_bytes(ch);
            if index == chars || bytes < encoded {
                return start;
            }
            bytes -= encoded;
        }
        text.len()
    }
    const ELLIPSIS: &str = "…";
    let size = end(text, chars, bytes);
    if size == text.len() || bytes < ELLIPSIS.len() {
        return text[..size].to_owned();
    }
    let size = end(text, chars - 1, bytes - ELLIPSIS.len());
    format!("{}{ELLIPSIS}", text[..size].trim_end())
}

fn clean_excerpt(text: &str) -> String {
    let mut cleaned = String::new();
    let mut blank = false;
    for line in text.lines() {
        let line = line.trim_end();
        if line.is_empty() {
            blank = !cleaned.is_empty();
            continue;
        }
        if !cleaned.is_empty() {
            cleaned.push('\n');
            if blank {
                cleaned.push('\n');
            }
        }
        cleaned.extend(line.chars().filter(|ch| !ch.is_control() || *ch == '\t'));
        blank = false;
    }
    cleaned.trim().to_owned()
}

fn turn_text(db: &Transaction, sid: &str, idle_seq: i64) -> Api<String> {
    let mut messages = db.prepare(
        "SELECT id,body FROM messages WHERE session_id=?1 AND seq<?2
         AND seq>coalesce((SELECT max(seq) FROM messages WHERE session_id=?1
             AND seq<?2 AND json_extract(body,'$.type')='idle'),0)
         AND json_extract(body,'$.type')='assistant'
         AND json_type(body,'$.metadata.gatewayCommand') IS NULL ORDER BY seq DESC",
    )?;
    let mut rows = messages.query(params![sid, idle_seq])?;
    while let Some(row) = rows.next()? {
        let body: Value = serde_json::from_str(&row.get::<_, String>(1)?)?;
        let text = body["content"]
            .as_array()
            .into_iter()
            .flatten()
            .filter(|part| part["type"] == "text")
            .filter_map(|part| part["text"].as_str())
            .collect::<Vec<_>>()
            .join("\n\n");
        let text = if !text.trim().is_empty() {
            text
        } else if let Some(text) = body["text"].as_str().filter(|text| !text.trim().is_empty()) {
            text.to_owned()
        } else {
            db.prepare(
                "SELECT text FROM parts WHERE session_id=? AND message_id=? ORDER BY ordinal",
            )?
            .query_map(params![sid, row.get::<_, String>(0)?], |r| {
                r.get::<_, String>(0)
            })?
            .collect::<rusqlite::Result<Vec<_>>>()?
            .join("\n\n")
        };
        let text = clean_excerpt(&text);
        if !text.is_empty() {
            return Ok(text);
        }
    }
    Ok(String::new())
}

fn fit_turn(mut body: Value, title: &str, text: &str) -> Option<String> {
    body["title"] = json!("");
    body["data"]["text"] = json!("");
    let budget = (BOX_BYTES - GCM_OVERHEAD).checked_sub(body.to_string().len())?;
    // Reserve room for the first title character and an ellipsis if the title must be clipped.
    let title_room = title.chars().next().map_or(0, json_text_bytes) + "…".len();
    let text = clipped(text, TURN_EXCERPT_CHARS, budget.saturating_sub(title_room));
    let text_bytes = text.chars().map(json_text_bytes).sum::<usize>();
    body["title"] = json!(clipped(title, usize::MAX, budget - text_bytes));
    body["data"]["text"] = json!(text);
    Some(body.to_string())
}

fn point(raw: &str) -> Api<PublicKey> {
    let bytes = STANDARD.decode(raw).map_err(|_| BAD)?;
    if bytes.len() != 65 || bytes[0] != 4 || STANDARD.encode(&bytes) != raw {
        return Err(BAD);
    }
    PublicKey::from_sec1_bytes(&bytes).map_err(|_| BAD)
}
fn secret(db: &Connection) -> Api<SecretKey> {
    if let Some(bytes) = db
        .query_row("SELECT value FROM secrets WHERE name='push'", [], |r| {
            r.get::<_, Vec<u8>>(0)
        })
        .optional()?
    {
        return SecretKey::from_slice(&bytes).map_err(|_| INTERNAL);
    }
    let key = SecretKey::try_generate().map_err(|_| INTERNAL)?;
    db.execute(
        "INSERT INTO secrets VALUES('push',?)",
        [key.to_bytes().as_slice()],
    )?;
    Ok(key)
}
fn callback(raw: &str, origin: &str) -> Api<()> {
    let url = Url::parse(raw).map_err(|_| BAD)?;
    let trusted = Url::parse(origin).map_err(|_| BAD)?;
    let check = |u: &Url| {
        u.scheme() == "https"
            && u.host_str().is_some()
            && u.username().is_empty()
            && u.password().is_none()
            && u.query().is_none()
            && u.fragment().is_none()
    };
    let token = url.path().strip_prefix("/v2/notify/").ok_or(BAD)?;
    if raw.chars().any(|c| c.is_control() || c.is_whitespace())
        || !check(&url)
        || !check(&trusted)
        || trusted.path() != "/"
        || url.origin() != trusted.origin()
        || token.is_empty()
        || token.contains('/')
        || raw.contains('\\')
        || raw.split('/').nth(2).is_none_or(|a| a.contains('@'))
        || raw
            .split_once("://")
            .and_then(|(_, host)| host.split_once('/'))
            .is_none_or(|(_, path)| format!("/{path}") != url.path())
    {
        return Err(BAD);
    }
    Ok(())
}
fn enabled(c: &Core) -> Api<&str> {
    c.config().push.relay_origin.as_deref().ok_or(MISSING)
}
async fn registry(State(g): State<Gateway>, Extension(p): Extension<Principal>) -> Output {
    g.run(move |c| {
        enabled(c)?;
        let mut devices = vec![];
        let mut s =
            c.db.prepare("SELECT ref FROM devices WHERE principal=? AND expires>? ORDER BY ref")?;
        for r in s.query_map(params![p.0, now()], |r| r.get::<_, String>(0))? {
            let id = r?;
            let mut sessions = json!({});
            for sid in
                c.db.prepare("SELECT sid FROM mutes WHERE ref=?")?
                    .query_map([&id], |r| r.get::<_, String>(0))?
            {
                sessions[sid?] = json!({"level":"none"});
            }
            devices.push(json!({"id":id,"sessions":sessions}));
        }
        Ok(Json(json!({"data":{"devices":devices}})))
    })
    .await
}
async fn register(
    State(g): State<Gateway>,
    Extension(p): Extension<Principal>,
    Path(id): Path<String>,
    Json(b): Json<Value>,
) -> Output {
    g.run(move|c|{
        let origin=enabled(c)?;
        if !uuid::Uuid::parse_str(&id).is_ok_and(|u|u.to_string()==id){return Err(BAD);}
        let raw=b["callbackURL"].as_str().ok_or(BAD)?;callback(raw,origin)?;
        let expires=b["expiresAt"].as_i64().filter(|n|*n>now()).ok_or(BAD)?;
        let pk=b["publicKey"].as_str().ok_or(BAD)?;point(pk)?;
        if b["platform"]!="android"||!b["name"].is_string(){return Err(BAD);}
        let level=b["settings"]["default"].as_str().filter(|s|matches!(*s,"all"|"attention")).ok_or(BAD)?;
        c.commit(|db,_|{
            if db.execute("INSERT INTO devices VALUES(?,?,?,?,?,?) ON CONFLICT(ref) DO UPDATE SET callback=excluded.callback,expires=excluded.expires,public_key=excluded.public_key,level=excluded.level WHERE principal=excluded.principal",params![id,p.0,raw,expires,pk,level])?==0{return Err(CONFLICT);}
            let public=secret(db)?.public_key().to_sec1_point(false);
            Ok(Json(json!({"data":{"publicKey":STANDARD.encode(public.as_bytes())}})))
        })
    }).await
}
async fn remove(
    State(g): State<Gateway>,
    Extension(p): Extension<Principal>,
    Path(id): Path<String>,
) -> Api<StatusCode> {
    g.run(move |c| {
        enabled(c)?;
        c.db.execute(
            "DELETE FROM devices WHERE ref=? AND principal=?",
            params![id, p.0],
        )?;
        Ok(StatusCode::NO_CONTENT)
    })
    .await
}
async fn mute(
    State(g): State<Gateway>,
    Extension(p): Extension<Principal>,
    Extension(scope): Extension<Scope>,
    Path((id, sid)): Path<(String, String)>,
    m: Method,
    body: Option<Json<Value>>,
) -> Api<StatusCode> {
    g.run(move |c| {
        enabled(c)?;
        let e = c.scope(scope.0.as_deref())?;
        c.commit(|db, _| {
            owned(db, &e, &sid)?;
            if !db.query_row(
                "SELECT EXISTS(SELECT 1 FROM devices WHERE ref=? AND principal=?)",
                params![id, p.0],
                |r| r.get::<_, bool>(0),
            )? {
                return Err(MISSING);
            }
            if m == Method::PUT {
                if body.is_none_or(|b| b["level"] != "none") {
                    return Err(BAD);
                }
                db.execute("INSERT OR IGNORE INTO mutes VALUES(?,?)", params![id, sid])?;
                clear(db, &e.id, &sid, Some(&id), None, None)?;
            } else {
                db.execute("DELETE FROM mutes WHERE ref=? AND sid=?", params![id, sid])?;
            }
            Ok(StatusCode::NO_CONTENT)
        })
    })
    .await
}
pub fn routes() -> Router<Gateway> {
    Router::new()
        .route("/api/experimental/push", get(registry))
        .route(
            "/api/experimental/push/device/{id}",
            put(register).delete(remove),
        )
}
pub fn scoped() -> Router<Gateway> {
    Router::new().route(
        "/api/experimental/push/device/{id}/session/{sid}",
        put(mute).delete(mute),
    )
}
fn clear(
    db: &Transaction,
    h: &str,
    sid: &str,
    device: Option<&str>,
    request: Option<&str>,
    view: Option<i64>,
) -> Api<()> {
    let rows=db.prepare("SELECT seq,ref,id,payload FROM alerts WHERE harness=?1 AND (sid=?2 OR json_extract(payload,'$.sessionID')=?2) AND (?3 IS NULL OR ref=?3) AND (?4 IS NULL OR id=?4) AND json_extract(payload,'$.type')!='clear' AND (?5 IS NULL OR (json_extract(payload,'$.type')='turn' AND json_extract(payload,'$.time')<=?5))")?.query_map(params![h,sid,device,request,view],|r|Ok((r.get::<_,i64>(0)?,r.get::<_,String>(1)?,r.get::<_,String>(2)?,r.get::<_,String>(3)?)))?.collect::<rusqlite::Result<Vec<_>>>()?;
    for (seq, dev, alert, raw) in rows {
        let original: Value = serde_json::from_str(&raw)?;
        let key = id("clear");
        let mut body = json!({"v":1,"id":key,"type":"clear","harnessID":h,"directory":original["directory"],"ids":[alert],"time":now().max(original["time"].as_i64().unwrap_or(0)+1),"data":{}});
        if let Some(root) = original.get("sessionID") {
            body["sessionID"] = root.clone();
        }
        db.execute("DELETE FROM alerts WHERE seq=?", [seq])?;
        db.execute(
            "INSERT INTO alerts(ref,harness,sid,id,payload) VALUES(?,?,?,?,?)",
            params![dev, h, sid, key, body.to_string()],
        )?;
    }
    Ok(())
}
pub fn intents(db: &Transaction, events: &[Value]) -> Api<()> {
    for ev in events {
        let d = &ev["data"];
        let Some(h) = d["harnessID"].as_str() else {
            continue;
        };
        let Some(sid) = d["sessionID"].as_str() else {
            continue;
        };
        let kind = match ev["type"].as_str() {
            Some("permission.asked") => "permission",
            Some("form.created") => "form",
            Some("session.execution.succeeded" | "session.execution.failed") => "turn",
            Some("form.replied" | "form.cancelled" | "permission.replied") => {
                if let Some(id) = d["id"].as_str() {
                    clear(db, h, sid, None, Some(id), None)?;
                }
                continue;
            }
            Some("session.deleted") => {
                clear(db, h, sid, None, None, None)?;
                continue;
            }
            Some("session.viewed") => {
                if let Some(view) = d["idle"].as_i64() {
                    clear(db, h, sid, None, None, Some(view))?;
                }
                continue;
            }
            _ => continue,
        };
        let mut time = now();
        let directory;
        let mut turn = None;
        let (key, data) = if kind == "turn" {
            let (dir, title, project, idle, mid, seq) = db.query_row(
                "SELECT s.directory,s.title,p.directory,s.idle,m.id,m.seq
                 FROM sessions s JOIN projects p ON p.id=s.project_id
                 JOIN messages m ON m.seq=(SELECT seq FROM messages WHERE session_id=s.id
                    AND json_extract(body,'$.type')='idle' ORDER BY seq DESC LIMIT 1)
                 WHERE s.id=? AND s.harness_id=?",
                params![sid, h],
                |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, String>(2)?,
                        r.get::<_, i64>(3)?,
                        r.get::<_, String>(4)?,
                        r.get::<_, i64>(5)?,
                    ))
                },
            )?;
            let title = title.trim();
            let title = if title.is_empty() {
                [&project, &dir]
                    .into_iter()
                    .find_map(|path| {
                        std::path::Path::new(path)
                            .file_name()
                            .and_then(|name| name.to_str())
                    })
                    .unwrap_or(&dir)
            } else {
                title
            };
            turn = Some((title.to_owned(), turn_text(db, sid, seq)?));
            directory = dir;
            time = idle;
            (
                mid,
                json!({"outcome":if ev["type"]=="session.execution.succeeded"{"succeeded"}else{"failed"}}),
            )
        } else {
            let key = d["id"].as_str().ok_or(INTERNAL)?;
            let (dir, raw) = db.query_row(
                "SELECT directory,body FROM requests WHERE id=?",
                [key],
                |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)),
            )?;
            directory = dir;
            let b: Value = serde_json::from_str(&raw)?;
            let data = if kind == "form" {
                let fields = b["fields"].as_array().ok_or(INTERNAL)?;
                let inline = sid != "global"
                    && matches!(fields.as_slice(),[f] if f["type"]=="string" && ["format","pattern","minLength","maxLength"].iter().all(|k|f.get(k).is_none()));
                let mut data = json!({"formID":key,"replySessionID":sid,"fieldCount":fields.len(),"inlineReply":inline});
                if inline {
                    data["fields"] = json!(fields);
                }
                data
            } else {
                let mut decisions = vec![];
                let opts = b["metadata"]["permissionOptions"]
                    .as_array()
                    .ok_or(INTERNAL)?;
                for (decision, k) in [
                    ("once", "allow_once"),
                    ("always", "allow_always"),
                    ("reject", "reject_once"),
                ] {
                    if opts.iter().filter(|o| o["kind"] == k).count() == 1 {
                        decisions.push(decision);
                    }
                }
                if b["metadata"].get("files").is_some() {
                    decisions.clear();
                }
                json!({"requestID":key,"replySessionID":sid,"action":b["action"],"resources":b["resources"],"resourceCount":b["resources"].as_array().map(Vec::len),"decisions":decisions,"truncated":b["metadata"].get("files").is_some()})
            };
            (key.to_owned(), data)
        };
        let mut body = json!({"v":1,"id":key,"type":kind,"time":time,"harnessID":h,"directory":directory,"data":data});
        let mut root = sid.to_owned();
        if sid != "global" {
            let mut seen = std::collections::HashSet::new();
            while seen.insert(root.clone()) {
                let parent=db.query_row("SELECT p.id FROM sessions c JOIN sessions p ON p.native=c.native_parent AND p.harness_id=c.harness_id WHERE c.id=?",[&root],|r|r.get::<_,String>(0)).optional()?;
                if let Some(parent) = parent {
                    root = parent;
                } else {
                    break;
                }
            }
            body["sessionID"] = json!(root);
        }
        if body.to_string().len() + GCM_OVERHEAD > BOX_BYTES && kind == "permission" {
            body["data"]["resources"] = json!([]);
            body["data"]["decisions"] = json!([]);
            body["data"]["truncated"] = json!(true);
        }
        if body.to_string().len() + GCM_OVERHEAD > BOX_BYTES && kind == "form" {
            body["data"].as_object_mut().unwrap().remove("fields");
            body["data"]["inlineReply"] = json!(false);
        }
        let body = if let Some((title, text)) = turn {
            let Some(payload) = fit_turn(body, &title, &text) else {
                tracing::warn!(
                    harness = h,
                    "Turn notification context exceeds the encrypted box limit"
                );
                continue;
            };
            payload
        } else {
            body.to_string()
        };
        db.execute("INSERT OR IGNORE INTO alerts(ref,harness,sid,id,payload) SELECT ref,?,?,?,? FROM devices d WHERE expires>? AND (?!='turn' OR level='all') AND NOT EXISTS(SELECT 1 FROM mutes WHERE ref=d.ref AND sid IN (?,?))",params![h,sid,key,body,now(),kind,sid,root])?;
    }
    Ok(())
}
fn envelope(private: &SecretKey, public: &str, dev: &str, body: &str) -> Api<Value> {
    if body.len() + GCM_OVERHEAD > BOX_BYTES {
        return Err(BAD);
    }
    let shared = diffie_hellman(private.to_nonzero_scalar(), point(public)?.as_affine());
    let mut key = [0; 32];
    Hkdf::<Sha256>::new(Some(dev.as_bytes()), shared.raw_secret_bytes())
        .expand(CONTEXT.as_bytes(), &mut key)
        .map_err(|_| INTERNAL)?;
    let mut nonce = [0u8; 12];
    OsRng.fill_bytes(&mut nonce);
    let sealed = Aes256Gcm::new((&key).into())
        .encrypt(
            (&nonce).into(),
            Payload {
                msg: body.as_bytes(),
                aad: format!("{CONTEXT}:{dev}").as_bytes(),
            },
        )
        .map_err(|_| INTERNAL)?;
    let mut buf = nonce.to_vec();
    buf.extend(sealed);
    Ok(json!({"v":2,"ref":dev,"box":STANDARD.encode(buf)}))
}
struct Job {
    seq: i64,
    dev: String,
    url: String,
    key: String,
    body: Value,
    expires: i64,
    kind: String,
}
enum Next {
    Send(Job),
    Sleep(Option<Duration>),
}
fn next(c: &mut Core) -> Api<Next> {
    let Some(origin) = c.config().push.relay_origin.clone() else {
        return Ok(Next::Sleep(None));
    };
    let t = now();
    c.db.execute("DELETE FROM devices WHERE expires<=?", [t])?;
    let row=c.db.query_row("SELECT a.seq,d.ref,d.callback,d.public_key,a.payload,a.due,d.expires FROM alerts a JOIN devices d ON d.ref=a.ref WHERE a.sent=0 AND (d.level='all' OR json_extract(a.payload,'$.type')!='turn') ORDER BY a.due,a.seq LIMIT 1",[],|r|Ok((r.get::<_,i64>(0)?,r.get::<_,String>(1)?,r.get::<_,String>(2)?,r.get::<_,String>(3)?,r.get::<_,String>(4)?,r.get::<_,i64>(5)?,r.get::<_,i64>(6)?))).optional()?;
    let Some((seq, dev, url, key, raw, due, expires)) = row else {
        return Ok(Next::Sleep(None));
    };
    if due > t {
        return Ok(Next::Sleep(Some(Duration::from_millis((due - t) as u64))));
    }
    if callback(&url, &origin).is_err() {
        c.db.execute("DELETE FROM devices WHERE ref=?", [dev])?;
        tracing::warn!("Retired push registration outside configured relay origin");
        return Ok(Next::Sleep(Some(Duration::ZERO)));
    }
    match envelope(&secret(&c.db)?, &key, &dev, &raw) {
        Ok(body) => Ok(Next::Send(Job {
            seq,
            dev,
            url,
            key,
            expires,
            body,
            kind: serde_json::from_str::<Value>(&raw)?["type"]
                .as_str()
                .filter(|kind| matches!(*kind, "turn" | "permission" | "form" | "clear"))
                .unwrap_or("unknown")
                .to_owned(),
        })),
        Err(_) => {
            c.db.execute("DELETE FROM alerts WHERE seq=?", [seq])?;
            tracing::warn!(seq, "Dropped push alert that could not be encrypted");
            Ok(Next::Sleep(Some(Duration::ZERO)))
        }
    }
}
pub fn start(g: Gateway) -> anyhow::Result<()> {
    let client = reqwest::Client::builder()
        .https_only(true)
        .no_proxy()
        .redirect(reqwest::redirect::Policy::none())
        .build()?;
    tokio::spawn(async move {
        let Ok(wake) = g.run(|c| Ok(c.work.clone())).await else {
            return;
        };
        loop {
            match g.run(next).await {
                Ok(Next::Sleep(None)) => wake.notified().await,
                Ok(Next::Sleep(Some(d))) => {
                    tokio::select! {_=wake.notified()=>(),_=tokio::time::sleep(d)=>()}
                }
                Ok(Next::Send(j)) => {
                    let sent = now();
                    let response = client
                        .post(&j.url)
                        .timeout(Duration::from_millis(
                            j.expires.saturating_sub(sent).clamp(0, 10_000) as u64,
                        ))
                        .json(&j.body)
                        .send()
                        .await;
                    let status = response.as_ref().map(|r| r.status().as_u16()).unwrap_or(0);
                    let retry = response
                        .as_ref()
                        .ok()
                        .and_then(|r| r.headers().get("retry-after")?.to_str().ok())
                        .and_then(|s| {
                            s.parse::<i64>()
                                .ok()
                                .and_then(|n| n.checked_mul(1000))
                                .and_then(|n| now().checked_add(n))
                                .or_else(|| {
                                    httpdate::parse_http_date(s)
                                        .ok()?
                                        .duration_since(std::time::UNIX_EPOCH)
                                        .ok()
                                        .map(|d| d.as_millis() as i64)
                                })
                        });
                    let result=g.run(move|c|{
                    if !c.db.query_row("SELECT EXISTS(SELECT 1 FROM devices WHERE ref=? AND callback=? AND public_key=?)",params![j.dev,j.url,j.key],|r|r.get::<_,bool>(0))?{return Ok(());}
                    match status{
                        404|410=>{
                            c.db.execute("DELETE FROM devices WHERE ref=?",[j.dev])?;
                            tracing::info!(status, "Relay retired push registration");
                        }
                        0|429|500..=599=>{
                            let minimum = if status == 429 {60_000} else {10_000};
                            let t = now();
                            let retry = retry.filter(|due| *due > t);
                            c.db.execute("UPDATE alerts SET delay=max(?,delay*2),due=min(?,coalesce(?,?+max(?,delay*2))) WHERE seq=?",params![minimum,j.expires,retry,t,minimum,j.seq])?;
                            tracing::warn!(status, seq=j.seq, kind=%j.kind, "Push relay delivery will retry");
                        }
                        200..=299=>{
                            c.db.execute("DELETE FROM alerts WHERE seq=? AND json_extract(payload,'$.type')='clear'",[j.seq])?;
                            c.db.execute("UPDATE alerts SET sent=1 WHERE seq=?",[j.seq])?;
                            tracing::info!(status, seq=j.seq, kind=%j.kind, "Push relay accepted delivery");
                        }
                        _=>{
                            c.db.execute("DELETE FROM alerts WHERE seq=?",[j.seq])?;
                            tracing::warn!(status, seq=j.seq, kind=%j.kind, "Push relay rejected delivery");
                        }
                    }Ok(())
                }).await;
                    if result.is_err() {
                        tracing::error!("Could not record push relay delivery result");
                        tokio::time::sleep(Duration::from_secs(10)).await;
                    }
                }
                Err(_) => {
                    tracing::error!("Push outbox read failed");
                    tokio::time::sleep(Duration::from_secs(10)).await;
                }
            }
        }
    });
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn turn_push_uses_current_assistant_text_and_respects_the_envelope_bound() {
        let scratch =
            tempfile::tempdir_in(std::path::Path::new(env!("CARGO_MANIFEST_DIR")).join("target"))
                .unwrap();
        let mut db = crate::store::open(scratch.path()).unwrap();
        let tx = db.transaction().unwrap();
        tx.execute_batch(
            "INSERT INTO harnesses VALUES('acp','{}',1,NULL);
             INSERT INTO projects VALUES('p','acp','/work/project');
             INSERT INTO sessions(id,harness_id,project_id,directory,title,created,updated,idle)
                VALUES('ses_test','acp','p','/work/project/nested','Actual session title',1,5,5);",
        )
        .unwrap();
        tx.execute("INSERT INTO devices VALUES('phone','test','https://relay.example/v2/notify/test',?,'','all')",
            [i64::MAX]).unwrap();
        for row in [
            json!({"id":"previous","type":"assistant","text":"old turn"}),
            json!({"id":"old_idle","type":"idle","outcome":"succeeded"}),
            json!({"id":"new","type":"assistant","content":[
                {"type":"reasoning","text":"private reasoning"},
                {"type":"text","text":format!("   First  \n\n\n   \nSecond {}   ","💡\"".repeat(300))}
            ]}),
            json!({"id":"status","type":"assistant","metadata":{"gatewayCommand":"status"},
                "content":[{"type":"text","text":"Gateway status snapshot"}]}),
            json!({"id":"new_idle","type":"idle","outcome":"succeeded"}),
        ] {
            insert_message(&tx, "ses_test", &row).unwrap();
        }
        let load = |tx: &Transaction, id: &str| -> (String, Value) {
            let raw: String = tx
                .query_row("SELECT payload FROM alerts WHERE id=?", [id], |r| r.get(0))
                .unwrap();
            let body = serde_json::from_str(&raw).unwrap();
            (raw, body)
        };
        intents(
            &tx,
            &[event(
                "session.execution.succeeded",
                "acp",
                "ses_test",
                json!({}),
            )],
        )
        .unwrap();
        let (raw, body) = load(&tx, "new_idle");
        assert_eq!(body["title"], "Actual session title");
        assert_eq!(body["directory"], "/work/project/nested");
        assert_eq!(body["harnessID"], "acp");
        let text = body["data"]["text"].as_str().unwrap();
        assert!(text.starts_with("First\n\nSecond "));
        assert!(text.ends_with('…'));
        assert_eq!(text.chars().count(), TURN_EXCERPT_CHARS);
        assert!(raw.len() + GCM_OVERHEAD <= BOX_BYTES);

        tx.execute(
            "UPDATE sessions SET title=' ',idle=6 WHERE id='ses_test'",
            [],
        )
        .unwrap();
        insert_message(
            &tx,
            "ses_test",
            &json!({"id":"quiet","type":"idle","outcome":"failed"}),
        )
        .unwrap();
        intents(
            &tx,
            &[event(
                "session.execution.failed",
                "acp",
                "ses_test",
                json!({}),
            )],
        )
        .unwrap();
        let (_, quiet) = load(&tx, "quiet");
        assert_eq!(quiet["title"], "project");
        assert_eq!(quiet["data"], json!({"outcome":"failed","text":""}));

        let fixed =
            json!({"harnessID":"acp","directory":format!("/{}", "d".repeat(1800)),"data":{}});
        let packed = fit_turn(fixed, &"title".repeat(500), &"💡\"".repeat(500)).unwrap();
        assert!(packed.len() + GCM_OVERHEAD <= BOX_BYTES);
        let packed: Value = serde_json::from_str(&packed).unwrap();
        assert!(packed["title"].as_str().unwrap().ends_with('…'));
        assert!(packed["data"]["text"].as_str().unwrap().ends_with('…'));
    }
}
