use crate::config::{Config, Entry};
use anyhow::{Context, Result, bail, ensure};
use axum::{
    Json,
    http::StatusCode,
    response::{IntoResponse, Response},
};
use base64::{
    Engine,
    engine::general_purpose::{STANDARD, URL_SAFE_NO_PAD},
};
use rand::{RngCore, rngs::OsRng};
use rusqlite::{Connection, OptionalExtension, Transaction, TransactionBehavior, params};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    fs,
    os::unix::fs::{DirBuilderExt, OpenOptionsExt},
    path::{Path, PathBuf},
    sync::{Arc, Mutex},
    time::{SystemTime, UNIX_EPOCH},
};
use subtle::ConstantTimeEq;
use tokio::sync::broadcast;

pub fn now() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_millis() as i64
}
pub fn id(prefix: &str) -> String {
    use rand::distributions::{Alphanumeric, DistString};
    use std::sync::atomic::{AtomicU64, Ordering};
    // Android recognizes server IDs with a 12-hex-digit tick and 14 base62 digits.
    static TICK: AtomicU64 = AtomicU64::new(0);
    let base = (now() as u64) << 12;
    let previous = TICK
        .fetch_update(Ordering::Relaxed, Ordering::Relaxed, |old| {
            Some(base.max(old + 1))
        })
        .unwrap();
    let tick = base.max(previous + 1);
    let ordered = if prefix == "ses" { !tick } else { tick };
    let random = Alphanumeric.sample_string(&mut OsRng, 14);
    format!("{prefix}_{:012x}{random}", ordered & 0xffff_ffff_ffff)
}
pub fn hash(s: &str) -> Vec<u8> {
    Sha256::digest(s.as_bytes()).to_vec()
}
fn secret<const N: usize>() -> String {
    let mut b = [0; N];
    OsRng.fill_bytes(&mut b);
    URL_SAFE_NO_PAD.encode(b)
}

pub fn open(dir: &Path) -> Result<Connection> {
    fs::DirBuilder::new()
        .recursive(true)
        .mode(0o700)
        .create(dir)?;
    let path = dir.join("linebreak.sqlite3");
    fs::OpenOptions::new()
        .create(true)
        .append(true)
        .mode(0o600)
        .open(&path)?;
    let mut db = Connection::open(path)?;
    db.execute_batch("PRAGMA journal_mode=WAL; PRAGMA foreign_keys=ON;")?;
    let tx = db.transaction_with_behavior(TransactionBehavior::Immediate)?;
    let version = tx.query_row("PRAGMA user_version", [], |r| r.get::<_, i64>(0))?;
    match version {
        0 => tx.execute_batch(include_str!("../migrations/001_core.sql"))?,
        1..=8 => (),
        _ => bail!("unsupported LiNEBREAK database version"),
    }
    if version < 2 {
        tx.execute_batch(include_str!("../migrations/002_acp.sql"))?;
    }
    if version < 3 {
        tx.execute_batch(include_str!("../migrations/003_interactive.sql"))?;
    }
    if version < 4 {
        tx.execute_batch(include_str!("../migrations/004_catalogs.sql"))?;
    }
    if version < 5 {
        tx.execute_batch(include_str!("../migrations/005_projects.sql"))?;
        crate::acp::catalog::backfill(&tx)
            .map_err(|_| anyhow::anyhow!("could not migrate harness catalogs"))?;
    }
    if version < 6 {
        tx.execute_batch(include_str!(
            "../migrations/006_deleted_project_sessions.sql"
        ))?;
    }
    if version < 7 {
        crate::acp::catalog::backfill_variants(&tx)
            .map_err(|_| anyhow::anyhow!("could not migrate model variants"))?;
    }
    if version < 8 {
        crate::files::recover_user_media(&tx)
            .map_err(|_| anyhow::anyhow!("could not migrate user attachments"))?;
        tx.pragma_update(None, "user_version", 8)?;
    }
    crate::acp::recover_codex_image_replays(&tx)
        .map_err(|_| anyhow::anyhow!("could not recover Codex replay attachments"))?;
    tx.execute_batch(
        "CREATE INDEX IF NOT EXISTS session_active ON sessions(harness_id) WHERE active IS NOT NULL;
         CREATE INDEX IF NOT EXISTS session_children ON sessions(harness_id, native_parent, updated DESC, id DESC) WHERE native_parent IS NOT NULL;
         CREATE INDEX IF NOT EXISTS session_archived ON sessions(harness_id, updated DESC, id DESC) WHERE archived IS NOT NULL;
         CREATE INDEX IF NOT EXISTS session_project ON sessions(project_id);",
    )?;
    tx.commit()?;
    Ok(db)
}
pub fn issue(config: &Config, db: &Connection, name: Option<String>, ttl: u64) -> Result<String> {
    ensure!(
        !config.server.urls.is_empty(),
        "set server.urls to an address the phone can reach"
    );
    let expires = i64::try_from(ttl)
        .ok()
        .and_then(|v| v.checked_mul(1000))
        .and_then(|v| v.checked_add(now()))
        .filter(|_| ttl > 0)
        .context("invalid pairing lifetime")?;
    let code = secret::<16>();
    let mut payload = json!({"code":code,"urls":config.server.urls});
    let device = match name.filter(|s| !s.trim().is_empty()) {
        Some(n) => {
            payload["name"] = json!(n);
            json!({"name":n})
        }
        None => {
            let hostname = fs::read_to_string("/proc/sys/kernel/hostname").unwrap_or_default();
            let hostname = hostname.trim();
            json!({"name":if hostname.is_empty() { "LiNEBREAK" } else { hostname }})
        }
    };
    let username = config
        .auth
        .basic
        .as_ref()
        .map(|b| b.username.as_str())
        .filter(|s| valid_user(s))
        .unwrap_or("paired");
    db.execute(
        "INSERT INTO pairing(hash,expires,username,device) VALUES(?,?,?,?)",
        params![hash(&code), expires, username, device.to_string()],
    )?;
    Ok(format!(
        "https://linebreak.cc/pair#{}",
        URL_SAFE_NO_PAD.encode(serde_json::to_vec(&payload)?)
    ))
}
fn valid_user(s: &str) -> bool {
    !s.trim().is_empty() && !s.contains(':') && !s.chars().any(char::is_control)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct Fault(pub StatusCode, pub &'static str);
pub type Api<T> = Result<T, Fault>;
pub const BAD: Fault = Fault(StatusCode::BAD_REQUEST, "InvalidRequest");
pub const MISSING: Fault = Fault(StatusCode::NOT_FOUND, "NotFound");
pub const LOCATION: Fault = Fault(StatusCode::NOT_FOUND, "LocationNotFoundError");
pub const CONFLICT: Fault = Fault(StatusCode::CONFLICT, "Conflict");
pub const UNAUTH: Fault = Fault(StatusCode::UNAUTHORIZED, "Unauthorized");
pub const INTERNAL: Fault = Fault(StatusCode::INTERNAL_SERVER_ERROR, "GatewayError");
impl IntoResponse for Fault {
    fn into_response(self) -> Response {
        let mut body = json!({"_tag":self.1});
        if self == crate::acp::UNSUPPORTED {
            body["message"] = json!("This harness does not support the requested operation.");
        } else if self == crate::projects::PROTECTED {
            body["message"] = json!(
                "A workspace root, the home directory, or the filesystem root cannot be removed."
            );
        } else if self == crate::projects::OUTSIDE {
            body["message"] = json!("The directory must remain at its authorized workspace path.");
        }
        (self.0, Json(body)).into_response()
    }
}
impl From<rusqlite::Error> for Fault {
    fn from(_: rusqlite::Error) -> Self {
        tracing::error!("SQLite operation failed");
        INTERNAL
    }
}
impl From<serde_json::Error> for Fault {
    fn from(_: serde_json::Error) -> Self {
        INTERNAL
    }
}

struct Settings {
    pub config: Config,
    pub entries: Vec<Entry>,
    basic: Option<(String, Vec<u8>)>,
    bearer: Option<Vec<u8>>,
}
impl Settings {
    fn new(config: Config, path: &Path, mock: bool, db: &Connection) -> Result<Self> {
        let basic = config
            .auth
            .basic
            .as_ref()
            .filter(|b| valid_user(&b.username))
            .and_then(|b| env_hash(&b.password_env).map(|p| (b.username.clone(), p)));
        let bearer = config
            .auth
            .bearer
            .as_ref()
            .and_then(|b| env_hash(&b.token_env));
        let paired: bool = db.query_row(
            "SELECT EXISTS(SELECT 1 FROM credentials WHERE revoked=0)",
            [],
            |r| r.get(0),
        )?;
        ensure!(
            basic.is_some() || bearer.is_some() || paired,
            "configure Basic or Bearer credentials, or provide an existing paired credential"
        );
        let entries = config.registry(path, mock)?;
        Ok(Self {
            config,
            entries,
            basic,
            bearer,
        })
    }
    fn persist(&self, tx: &Transaction) -> rusqlite::Result<()> {
        tx.execute("UPDATE harnesses SET installed=0", [])?;
        for e in &self.entries {
            tx.execute("INSERT INTO harnesses(id,descriptor,installed) VALUES(?,?,1) ON CONFLICT(id) DO UPDATE SET installed=1,descriptor=excluded.descriptor",params![e.id,e.wire().to_string()])?;
            for root in &e.roots {
                tx.execute(
                    "INSERT INTO projects SELECT ?1,?2,?3 WHERE NOT EXISTS (
                        SELECT 1 FROM project_tombstones WHERE harness_id=?2 AND directory=?3)
                     ON CONFLICT(harness_id,directory) DO NOTHING",
                    params![id("proj"), e.id, root.to_str()],
                )?;
            }
        }
        Ok(())
    }
}
fn env_hash(name: &str) -> Option<Vec<u8>> {
    std::env::var(name)
        .ok()
        .filter(|s| !s.is_empty())
        .map(|s| hash(&s))
}
pub struct Core {
    pub waiters: crate::acp::bridge::Waiters,
    pub work: Arc<tokio::sync::Notify>,
    pub bindings: std::collections::HashMap<u64, crate::acp::Binding>,
    pub db: Connection,
    _server_lock: fs::File,
    settings: Settings,
    path: PathBuf,
    mock: bool,
    pub service_transition: bool,
    pub events: broadcast::Sender<String>,
}
impl Core {
    pub fn start(path: PathBuf, mock: bool) -> Result<Self> {
        let cfg = Config::load(&path)?;
        let dir = cfg.data_dir(&path)?;
        let mut db = open(&dir)?;
        db.execute_batch("CREATE TEMP TABLE deleting_projects (id TEXT PRIMARY KEY)")?;
        let lock = fs::OpenOptions::new()
            .create(true)
            .append(true)
            .mode(0o600)
            .open(dir.join("serve.lock"))?;
        lock.try_lock()
            .context("another LiNEBREAK service owns this data directory")?;
        let settings = Settings::new(cfg, &path, mock, &db)?;
        let tx = db.transaction()?;
        settings.persist(&tx)?;
        // A mock turn left active at process exit is terminal, never replay its input.
        let running = tx
            .prepare("SELECT id,active,harness_id FROM sessions WHERE active IS NOT NULL")?
            .query_map([], |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, String>(2)?,
                ))
            })?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        for (sid, mid, h) in running {
            let error =
                json!({"type":"interrupted","message":"LiNEBREAK restarted during the turn."});
            tx.execute("UPDATE messages SET body=json_set(body,'$.error',json(?)) WHERE session_id=? AND id=?",params![error.to_string(),sid,mid])?;
            insert_message(
                &tx,
                &sid,
                &json!({"id":id("msg"),"type":"idle","outcome":"failed","error":error}),
            )?;
            tx.execute("UPDATE sessions SET active=NULL, superseded=NULL, idle=MAX(updated+1,?), updated=MAX(updated+1,?) WHERE id=?",params![now(),now(),sid])?;
            crate::push::intents(
                &tx,
                &[event("session.execution.failed", &h, &sid, json!({}))],
            )
            .map_err(|_| anyhow::anyhow!("could not persist turn recovery"))?;
        }
        tx.commit()?;
        // Room for bursts of SSE events (such as bulk deletions or busy runs) without lagging clients.
        let (events, _) = broadcast::channel(1024);
        let mut core = Self {
            db,
            waiters: Default::default(),
            work: Default::default(),
            bindings: Default::default(),
            _server_lock: lock,
            settings,
            path,
            mock,
            service_transition: false,
            events,
        };
        crate::acp::bridge::recover(&mut core)
            .map_err(|_| anyhow::anyhow!("could not recover pending requests"))?;
        Ok(core)
    }
    pub fn reload(&mut self) -> Result<()> {
        let cfg = Config::load(&self.path)?;
        self.apply_config(cfg)
    }
    pub fn apply_config(&mut self, cfg: Config) -> Result<()> {
        let next = self.reload_settings(cfg)?;
        let tx = self.db.transaction()?;
        next.persist(&tx)?;
        tx.commit()?;
        for e in self.entries() {
            if let Some(h) = &e.host {
                h.retire();
            }
        }
        self.settings = next;
        self.work.notify_one();
        Ok(())
    }
    fn reload_settings(&self, cfg: Config) -> Result<Settings> {
        ensure!(
            !self.requires_restart(&cfg)?,
            "listener and data directory changes require restart"
        );
        Settings::new(cfg, &self.path, self.mock, &self.db)
    }
    pub fn requires_restart(&self, cfg: &Config) -> Result<bool> {
        Ok(cfg.server.listen != self.settings.config.server.listen
            || cfg.data_dir(&self.path)? != self.settings.config.data_dir(&self.path)?)
    }
    pub fn validate_config(&self, cfg: Config) -> Result<()> {
        Settings::new(cfg, &self.path, self.mock, &self.db).map(|_| ())
    }
    pub fn require_service_ready(&self) -> Api<()> {
        if self.service_transition {
            return Err(crate::control::TRANSITION);
        }
        Ok(())
    }
    pub fn config(&self) -> &Config {
        &self.settings.config
    }
    pub fn config_path(&self) -> &Path {
        &self.path
    }
    pub fn active_sessions(&self) -> Api<usize> {
        let count: i64 = self.db.query_row(
            "SELECT COUNT(*) FROM sessions WHERE active IS NOT NULL",
            [],
            |r| r.get(0),
        )?;
        Ok(count.max(0) as usize)
    }
    pub fn entries(&self) -> &[Entry] {
        &self.settings.entries
    }
    pub fn scope(&self, requested: Option<&str>) -> Api<Entry> {
        let entries = self.entries();
        let fallback = self
            .config()
            .server
            .default_harness
            .as_deref()
            .or_else(|| if let [e] = entries { Some(&e.id) } else { None });
        let key = requested
            .or(fallback)
            .ok_or(Fault(StatusCode::BAD_REQUEST, "HarnessRequired"))?;
        entries.iter().find(|e| e.id == key).cloned().ok_or(MISSING)
    }
    pub fn authenticate(&self, auth: &str) -> Api<String> {
        let (scheme, value) = auth.split_once(' ').ok_or(UNAUTH)?;
        if scheme.eq_ignore_ascii_case("Bearer")
            && self
                .settings
                .bearer
                .as_ref()
                .is_some_and(|b| bool::from(b.ct_eq(&hash(value))))
        {
            return Ok("bearer".into());
        }
        if scheme.eq_ignore_ascii_case("Basic") {
            let raw = String::from_utf8(STANDARD.decode(value).map_err(|_| UNAUTH)?)
                .map_err(|_| UNAUTH)?;
            let (user, password) = raw.split_once(':').ok_or(UNAUTH)?;
            let digest = hash(password);
            if self
                .settings
                .basic
                .as_ref()
                .is_some_and(|(u, p)| u == user && bool::from(p.ct_eq(&digest)))
            {
                return Ok(format!("basic:{user}"));
            }
            let paired:bool=self.db.query_row("SELECT EXISTS(SELECT 1 FROM credentials WHERE hash=? AND username=? AND revoked=0)",params![digest,user],|r|r.get(0))?;
            if paired {
                return Ok(format!("paired:{}", URL_SAFE_NO_PAD.encode(digest)));
            }
        }
        Err(UNAUTH)
    }
    pub fn redeem(&mut self, code: &str) -> Api<Value> {
        if !crate::config::identifier(code) {
            return Err(UNAUTH);
        }
        let tx = self
            .db
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        let (user, device): (String, String) = tx
            .query_row(
                "DELETE FROM pairing WHERE hash=? AND expires>? RETURNING username,device",
                params![hash(code), now()],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()?
            .ok_or(UNAUTH)?;
        let token = secret::<32>();
        tx.execute(
            "INSERT INTO credentials(hash,username,device) VALUES(?,?,?)",
            params![hash(&token), user, device],
        )?;
        tx.commit()?;
        Ok(json!({"token":token,"username":user,"device":serde_json::from_str::<Value>(&device)?}))
    }
    pub fn commit<T>(&mut self, f: impl FnOnce(&Transaction, &mut Vec<Value>) -> Api<T>) -> Api<T> {
        let tx = self
            .db
            .transaction_with_behavior(TransactionBehavior::Immediate)?;
        let mut out = vec![];
        let value = f(&tx, &mut out)?;
        crate::push::intents(&tx, &out)?;
        tx.commit()?;
        self.work.notify_one();
        for event in out {
            let _ = self.events.send(event.to_string());
        }
        Ok(value)
    }
}
pub fn insert_message(tx: &Transaction, sid: &str, body: &Value) -> rusqlite::Result<()> {
    tx.execute(
        "INSERT INTO messages(session_id,id,body) VALUES(?,?,?)",
        params![sid, body["id"].as_str(), body.to_string()],
    )?;
    Ok(())
}
pub fn event(kind: &str, h: &str, sid: &str, mut fields: Value) -> Value {
    fields["harnessID"] = json!(h);
    fields["sessionID"] = json!(sid);
    json!({"type":kind,"data":fields})
}
#[derive(Clone)]
pub struct Gateway {
    core: Arc<Mutex<Core>>,
    pub project_gate: Arc<tokio::sync::Mutex<()>>,
    pub update_in_progress: Arc<std::sync::atomic::AtomicBool>,
    pub shutdown: tokio::sync::watch::Sender<bool>,
    pub reexec: Arc<Mutex<Option<PathBuf>>>,
}
impl Gateway {
    pub fn new(core: Core) -> Self {
        let (shutdown, _) = tokio::sync::watch::channel(false);
        Self {
            core: Arc::new(Mutex::new(core)),
            project_gate: Default::default(),
            update_in_progress: Arc::new(std::sync::atomic::AtomicBool::new(false)),
            shutdown,
            reexec: Arc::new(Mutex::new(None)),
        }
    }
    pub async fn entry(&self, scope: &crate::http::Scope) -> Api<Entry> {
        let requested = scope.0.clone();
        self.run(move |c| c.scope(requested.as_deref())).await
    }
    pub async fn run<T: Send + 'static>(
        &self,
        f: impl FnOnce(&mut Core) -> Api<T> + Send + 'static,
    ) -> Api<T> {
        let inner = self.core.clone();
        tokio::task::spawn_blocking(move || f(&mut *inner.lock().map_err(|_| INTERNAL)?))
            .await
            .map_err(|_| INTERNAL)?
    }
}
