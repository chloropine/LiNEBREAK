use crate::{
    config::{Entry, identifier},
    http::Scope,
    store::*,
};
use axum::{
    Extension, Json,
    extract::{Path, Query, State},
    http::StatusCode,
};
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use hmac::{Hmac, Mac};
use rusqlite::{Connection, OptionalExtension, Row, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::Sha256;

pub type Output = Api<Json<Value>>;
fn data(value: Value) -> Json<Value> {
    Json(json!({"data":value}))
}

const SESSION: &str =
    "SELECT id,project_id,directory,title,created,updated,idle,viewed,archived,read_only,harness_id,catalog,
        (SELECT parent.id FROM sessions AS parent WHERE parent.native=sessions.native_parent AND parent.harness_id=sessions.harness_id)
        FROM sessions";
fn session(r: &Row) -> rusqlite::Result<Value> {
    let mut time = json!({"created":r.get::<_,i64>(4)?,"updated":r.get::<_,i64>(5)?});
    for (col, key) in [(6, "idle"), (7, "viewed"), (8, "archived")] {
        if let Some(v) = r.get::<_, Option<i64>>(col)? {
            time[key] = json!(v);
        }
    }
    let mut session = json!({"id":r.get::<_,String>(0)?,"projectID":r.get::<_,String>(1)?,"location":{"directory":r.get::<_,String>(2)?},
        "title":r.get::<_,String>(3)?,"time":time,"readOnly":r.get::<_,bool>(9)?});
    let harness: String = r.get(10)?;
    if harness == "mock" {
        session["agent"] = json!("build");
        session["model"] = json!({"id":"echo","providerID":"mock"});
    } else if let Ok(c) = serde_json::from_str(&r.get::<_, String>(11)?) {
        crate::acp::catalog::selected(&mut session, &c, &harness);
    }
    if let Some(parent) = r.get::<_, Option<String>>(12)? {
        session["parentID"] = json!(parent);
    }
    Ok(session)
}
pub fn owned(db: &Connection, e: &Entry, sid: &str) -> Api<Value> {
    let s = db
        .query_row(
            &format!("{SESSION} WHERE harness_id=? AND id=? AND project_id NOT IN (SELECT id FROM deleting_projects)"),
            params![e.id, sid],
            session,
        )
        .optional()?
        .ok_or(MISSING)?;
    e.directory(s["location"]["directory"].as_str().ok_or(INTERNAL)?)
        .ok_or(MISSING)?;
    Ok(s)
}
pub fn deleted_project_session(db: &Connection, sid: &str) -> Api<bool> {
    Ok(db.query_row(
        "SELECT EXISTS(SELECT 1 FROM deleted_project_sessions WHERE id=?)",
        [sid],
        |r| r.get(0),
    )?)
}

pub fn executable(e: &Entry) -> Api<()> {
    if e.id != "mock" {
        return Err(Fault(StatusCode::SERVICE_UNAVAILABLE, "HarnessUnavailable"));
    }
    Ok(())
}

#[derive(Deserialize)]
pub struct Location {
    pub directory: String,
}
#[derive(Deserialize)]
pub struct Create {
    pub id: Option<String>,
    pub location: Location,
}
pub async fn create(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Json(input): Json<Create>,
) -> Output {
    let entry = g.entry(&scope).await?;
    if entry.host.is_some() {
        return crate::acp::routes::create(g, entry, input).await;
    }
    let _projects = g.project_gate.lock().await;
    g.run(move |core| {
        let entry = core.scope(scope.0.as_deref())?;
        let sid = input.id.unwrap_or_else(|| id("ses"));
        if !sid.strip_prefix("ses_").is_some_and(identifier) {
            return Err(BAD);
        }
        core.commit(|tx, events| {
            let existing: Option<(String, String)> = tx
                .query_row(
                    "SELECT harness_id, directory FROM sessions WHERE id=?",
                    [&sid],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )
                .optional()?;
            let directory = entry.directory(&input.location.directory);
            if let Some((owner, original)) = existing {
                if owner != entry.id
                    || directory.as_deref() != Some(std::path::Path::new(&original))
                {
                    return Err(CONFLICT);
                }
                return Ok(data(owned(tx, &entry, &sid)?));
            }

            if deleted_project_session(tx, &sid)?
                || tx.query_row(
                    "SELECT EXISTS(SELECT 1 FROM admissions WHERE id=?)",
                    [&sid],
                    |r| r.get::<_, bool>(0),
                )?
            {
                return Err(CONFLICT);
            }
            executable(&entry)?;
            let directory = directory.ok_or(LOCATION)?;
            let project = crate::projects::for_mock_session(tx, &entry, &directory)?;
            let created = now();
            tx.execute(
                "INSERT INTO sessions(id,harness_id,project_id,directory,title,created,updated)
                 VALUES(?,?,?,?,'New session',?,?)",
                params![sid, entry.id, project, directory.to_str(), created, created],
            )?;
            events.push(event("session.created", &entry.id, &sid, json!({})));
            Ok(data(owned(tx, &entry, &sid)?))
        })
    })
    .await
}
pub async fn get(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Path(sid): Path<String>,
) -> Output {
    crate::acp::hydrate(&g, &scope, &sid).await?;
    g.run(move |c| Ok(data(owned(&c.db, &c.scope(scope.0.as_deref())?, &sid)?)))
        .await
}
#[derive(Deserialize)]
pub struct Patch {
    title: Option<String>,
    archived: Option<bool>,
}
pub async fn patch(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Path(sid): Path<String>,
    Json(p): Json<Patch>,
) -> Api<StatusCode> {
    g.run(move|c|{
        let e=c.scope(scope.0.as_deref())?;
        c.commit(|tx,out|{
            let session=owned(tx,&e,&sid)?;
            if p.title.is_none() && p.archived.is_none(){return Err(BAD);}
            if let Some(mut title)=p.title{
                if title.trim().is_empty(){
                    let first: Option<String> = tx.query_row(
                        "SELECT json_extract(body,'$.text') FROM messages
                         WHERE session_id=? AND json_extract(body,'$.type')='user' ORDER BY seq LIMIT 1",
                        [&sid], |r| r.get(0),
                    ).optional()?;
                    title = first.as_deref().and_then(|s|s.lines().find(|line|!line.trim().is_empty()))
                        .unwrap_or("New session").to_owned();
                }
                if session["title"]!=title{
                    tx.execute("UPDATE sessions SET title=?,local_title=1,updated=max(updated+1,?) WHERE id=?",params![title,now(),sid])?;
                    out.push(event("session.renamed",&e.id,&sid,json!({"title":title})));
                }
            }
            if let Some(flag)=p.archived && flag==session["time"]["archived"].is_null(){
                tx.execute("UPDATE sessions SET archived=?,updated=max(updated+1,?) WHERE id=?",params![flag.then(now),now(),sid])?;
                out.push(event(if flag{"session.archived"}else{"session.unarchived"},&e.id,&sid,json!({})));
            }
            Ok(StatusCode::NO_CONTENT)
        })
    }).await
}
pub async fn delete(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Path(sid): Path<String>,
) -> Api<StatusCode> {
    g.run(move |c| {
        let e = c.scope(scope.0.as_deref())?;
        c.commit(|tx, out| {
            owned(tx, &e, &sid)?;
            remove(tx, out, &e.id, &sid)
        })?;
        if let Some(h) = &e.host {
            h.forget(&sid);
        }
        Ok(StatusCode::NO_CONTENT)
    })
    .await
}
pub fn remove(tx: &rusqlite::Transaction, out: &mut Vec<Value>, h: &str, sid: &str) -> Api<()> {
    tx.execute("INSERT OR IGNORE INTO tombstones SELECT harness_id,native FROM sessions WHERE id=? AND harness_id=? AND native IS NOT NULL",params![sid,h])?;
    if tx.execute(
        "DELETE FROM sessions WHERE id=? AND harness_id=?",
        params![sid, h],
    )? > 0
    {
        out.push(event("session.deleted", h, sid, json!({})));
    }
    Ok(())
}
#[derive(Deserialize)]
pub struct View {
    idle: i64,
}
pub async fn view(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Path(sid): Path<String>,
    Json(v): Json<View>,
) -> Api<StatusCode> {
    g.run(move |c| {
        let e = c.scope(scope.0.as_deref())?;
        c.commit(|tx, out| {
            owned(tx, &e, &sid)?;
            if tx.execute(
                "UPDATE sessions SET viewed=? WHERE id=? AND (viewed IS NULL OR viewed<?)",
                params![v.idle, sid, v.idle],
            )? > 0
            {
                out.push(event("session.viewed", &e.id, &sid, json!({"idle":v.idle})));
            }
            Ok(StatusCode::NO_CONTENT)
        })
    })
    .await
}

#[derive(Default, Serialize, Deserialize, PartialEq)]
struct Filters {
    #[serde(rename = "parentID")]
    parent: Option<String>,
    archived: Option<bool>,
    search: Option<String>,
    order: Option<String>,
}
#[derive(Deserialize)]
pub struct Page {
    cursor: Option<String>,
    limit: Option<i64>,
    #[serde(rename = "parentID")]
    parent: Option<String>,
    archived: Option<bool>,
    search: Option<String>,
    order: Option<String>,
}
#[derive(Serialize, Deserialize)]
struct Cursor {
    harness: String,
    session: Option<String>,
    filters: Filters,
    key: i64,
    id: String,
}
type Sign = Hmac<Sha256>;
fn signer(db: &Connection) -> Api<Sign> {
    let key: Vec<u8> = db.query_row("SELECT value FROM secrets WHERE name='cursor'", [], |r| {
        r.get(0)
    })?;
    Sign::new_from_slice(&key).map_err(|_| INTERNAL)
}
impl Cursor {
    fn encode(&self, db: &Connection) -> Api<String> {
        let bytes = serde_json::to_vec(self)?;
        let mut mac = signer(db)?;
        mac.update(&bytes);
        Ok(format!(
            "{}.{}",
            URL_SAFE_NO_PAD.encode(bytes),
            URL_SAFE_NO_PAD.encode(mac.finalize().into_bytes())
        ))
    }
    fn decode(token: &str, db: &Connection) -> Api<Self> {
        let (body, sig) = token.split_once('.').ok_or(BAD)?;
        let bytes = URL_SAFE_NO_PAD.decode(body).map_err(|_| BAD)?;
        let mut mac = signer(db)?;
        mac.update(&bytes);
        mac.verify_slice(&URL_SAFE_NO_PAD.decode(sig).map_err(|_| BAD)?)
            .map_err(|_| BAD)?;
        serde_json::from_slice(&bytes).map_err(|_| BAD)
    }
}
impl Page {
    fn resolve(self, db: &Connection, h: &str, sid: Option<&str>) -> Api<(Cursor, i64)> {
        let limit = self.limit.unwrap_or(i64::MAX);
        let filters = Filters {
            parent: self.parent,
            archived: self.archived,
            search: self.search,
            order: self.order,
        };
        if limit < 1 || filters.order.as_deref().is_some_and(|o| o != "desc") {
            return Err(BAD);
        }
        let cursor = if let Some(token) = self.cursor {
            let c = Cursor::decode(&token, db)?;
            let f = &filters;
            if c.harness != h
                || c.session.as_deref() != sid
                || (f.parent.is_some() && f.parent != c.filters.parent)
                || (f.archived.is_some() && f.archived != c.filters.archived)
                || (f.search.is_some() && f.search != c.filters.search)
            {
                return Err(BAD);
            }
            c
        } else {
            Cursor {
                harness: h.into(),
                session: sid.map(str::to_owned),
                filters,
                key: i64::MAX,
                id: String::new(),
            }
        };
        Ok((cursor, limit))
    }
}
fn page_response(
    db: &Connection,
    mut cursor: Cursor,
    limit: i64,
    mut rows: Vec<(i64, String, Value)>,
) -> Output {
    let next = if rows.len() as i64 > limit {
        rows.pop();
        let (key, id, _) = rows.last().ok_or(INTERNAL)?;
        cursor.key = *key;
        cursor.id = id.clone();
        Some(cursor.encode(db)?)
    } else {
        None
    };
    let mut response = json!({"data":rows.into_iter().map(|(_,_,v)|v).collect::<Vec<_>>()});
    if let Some(next) = next {
        response["cursor"] = json!({"next":next});
    }
    Ok(Json(response))
}
fn visible_dir(e: &Entry, raw: &str, cache: &mut std::collections::HashMap<String, bool>) -> bool {
    if let Some(&ok) = cache.get(raw) {
        return ok;
    }
    let path = std::path::Path::new(raw);
    let ok = e.roots.iter().any(|r| path.starts_with(r)) && e.directory(raw).is_some();
    cache.insert(raw.to_owned(), ok);
    ok
}

pub async fn list(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Query(page): Query<Page>,
) -> Output {
    if page.cursor.is_none() {
        let entry = g.entry(&scope).await?;
        if entry.host.is_some() {
            let root_list = page.archived != Some(true)
                && page.parent.as_deref().is_none_or(|p| p == "null")
                && page.search.as_deref().is_none_or(str::is_empty);
            crate::acp::sync_sessions(&g, entry, root_list).await;
        }
    }
    g.run(move |c| {
        use rusqlite::{params_from_iter, types::Value as SqlValue};
        let e = c.scope(scope.0.as_deref())?;
        let (cur, limit) = page.resolve(&c.db, &e.id, None)?;
        let mut sql = format!("{SESSION} WHERE harness_id=?1");
        let mut binds: Vec<SqlValue> = vec![e.id.clone().into()];
        if let Some(parent) = cur.filters.parent.as_deref() {
            if parent == "null" {
                sql.push_str(" AND native_parent IS NULL");
            } else {
                let native_parent: Option<String> =
                    c.db.query_row(
                        "SELECT native FROM sessions WHERE id=? AND harness_id=?",
                        params![parent, e.id],
                        |r| r.get(0),
                    )
                    .optional()?
                    .flatten();
                let Some(native_parent) = native_parent else {
                    return page_response(&c.db, cur, limit, vec![]);
                };
                binds.push(native_parent.into());
                sql.push_str(&format!(" AND native_parent=?{}", binds.len()));
            }
        }
        match cur.filters.archived {
            Some(true) => sql.push_str(" AND archived IS NOT NULL"),
            Some(false) => sql.push_str(" AND archived IS NULL"),
            None => {}
        }
        if let Some(search) = cur.filters.search.as_deref().filter(|s| !s.is_empty()) {
            binds.push(search.to_owned().into());
            sql.push_str(&format!(
                " AND instr(lower(title),lower(?{}))>0",
                binds.len()
            ));
        }
        let key_idx = binds.len() + 1;
        let id_idx = binds.len() + 2;
        binds.push(cur.key.into());
        binds.push(cur.id.clone().into());
        sql.push_str(&format!(
            " AND (updated,id)<(?{key_idx},?{id_idx}) ORDER BY updated DESC,id DESC"
        ));
        let mut stmt = c.db.prepare(&sql)?;
        let mut candidates = stmt.query(params_from_iter(binds))?;
        let mut dir_ok = std::collections::HashMap::new();
        let mut rows = vec![];
        while let Some(row) = candidates.next()? {
            let dir: String = row.get(2)?;
            if visible_dir(&e, &dir, &mut dir_ok) {
                rows.push((row.get(5)?, row.get(0)?, session(row)?));
                if rows.len() as i64 > limit {
                    break;
                }
            }
        }
        page_response(&c.db, cur, limit, rows)
    })
    .await
}
pub async fn active(State(g): State<Gateway>, Extension(scope): Extension<Scope>) -> Output {
    g.run(move |c| {
        let e = c.scope(scope.0.as_deref())?;
        let mut stmt = c.db.prepare(
            "SELECT id,directory FROM sessions WHERE harness_id=? AND active IS NOT NULL",
        )?;
        let mut dir_ok = std::collections::HashMap::new();
        let mut result = json!({});
        for s in stmt.query_map([&e.id], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
        })? {
            let (sid, dir) = s?;
            if visible_dir(&e, &dir, &mut dir_ok) {
                result[sid] = json!({"type": "busy"});
            }
        }
        Ok(data(result))
    })
    .await
}
fn transcript(db: &Connection, sid: &str, mid: &str, raw: &str) -> Api<Value> {
    let mut msg: Value = serde_json::from_str(raw)?;
    if msg["type"] == "assistant" && !msg["content"].is_array() {
        let mut stmt=db.prepare("SELECT id,ordinal,text FROM parts WHERE session_id=? AND message_id=? ORDER BY ordinal")?;
        let parts = stmt
            .query_map(params![sid, mid], |r| {
                Ok(json!({
                    "type": "text", "id": r.get::<_,String>(0)?,
                    "ordinal": r.get::<_,i64>(1)?, "text": r.get::<_,String>(2)?
                }))
            })?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        msg["content"] = json!(parts);
    }
    Ok(msg)
}
pub async fn messages(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Path(sid): Path<String>,
    Query(page): Query<Page>,
) -> Output {
    crate::acp::hydrate(&g, &scope, &sid).await?;
    g.run(move|c|{
        let e=c.scope(scope.0.as_deref())?;owned(&c.db,&e,&sid)?;
        let (cur,limit)=page.resolve(&c.db,&e.id,Some(&sid))?;
        let mut stmt=c.db.prepare("SELECT seq,id,body FROM messages WHERE session_id=? AND seq<? ORDER BY seq DESC LIMIT ?")?;
        // Replay may reconcile sequence numbers across a gateway restart. The
        // cursor carries the stable message ID as well as its original boundary.
        let boundary=if cur.id.is_empty(){cur.key}else{
            c.db.query_row("SELECT seq FROM messages WHERE session_id=? AND id=?",params![sid,cur.id],|r|r.get(0)).optional()?.ok_or(BAD)?
        };
        let mut rows=stmt.query(params![sid,boundary,limit.saturating_add(1)])?;
        let mut result=vec![];
        while let Some(r)=rows.next()?{
            let mid:String=r.get(1)?;let msg=transcript(&c.db,&sid,&mid,&r.get::<_,String>(2)?)?;
            result.push((r.get(0)?,mid,msg));
        }
        page_response(&c.db,cur,limit,result)
    }).await
}
pub async fn message(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Path((sid, mid)): Path<(String, String)>,
) -> Output {
    crate::acp::hydrate(&g, &scope, &sid).await?;
    g.run(move |c| {
        owned(&c.db, &c.scope(scope.0.as_deref())?, &sid)?;
        let raw: String =
            c.db.query_row(
                "SELECT body FROM messages WHERE session_id=? AND id=?",
                params![sid, mid],
                |r| r.get(0),
            )
            .optional()?
            .ok_or(MISSING)?;
        Ok(data(transcript(&c.db, &sid, &mid, &raw)?))
    })
    .await
}
