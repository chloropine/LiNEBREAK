mod attachments;
pub mod bridge;
pub mod catalog;
mod commands;
mod history;
mod projection;
pub mod routes;
pub mod scanner;
pub(crate) mod transport;
pub mod workspace;

use crate::{config::Entry, store::*};
use axum::http::StatusCode;
pub(crate) use history::recover_codex_image_replays;
use history::{import_batch, reconcile, resolve_records};
use projection::{Frames, Projection};
use rusqlite::params;
use serde_json::{Value, json};
use std::{
    collections::{HashMap, HashSet},
    path::PathBuf,
    sync::{
        Arc, Mutex, RwLock,
        atomic::{AtomicBool, Ordering},
    },
    time::{Duration, Instant},
};
use tokio::sync::{Mutex as AsyncMutex, RwLock as AsyncRwLock, watch};
use transport::{Failure, Worker};

const MIN_DISCOVERY_COOLDOWN: Duration = Duration::from_secs(10);
const MAX_DISCOVERY_COOLDOWN: Duration = Duration::from_secs(60);
const INITIAL_DISCOVERY_WAIT: Duration = Duration::from_millis(1500);
const COLD_FIRST_PAGE_EXTRA_WAIT: Duration = Duration::from_millis(1500);
const WARM_DISCOVERY_WAIT: Duration = Duration::from_secs(1);
const DISCOVERY_CHUNK_LIST: usize = 200;
const DISCOVERY_CHUNK_SCAN: usize = 25;

#[derive(Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
enum DiscoveryPhase {
    Starting = 0,
    Initialized = 1,
    FirstPage = 2,
    Done = 3,
}

struct DiscoveryRun {
    phase: watch::Sender<DiscoveryPhase>,
    client_returned_early: AtomicBool,
}

#[derive(Default)]
struct DiscoveryState {
    in_flight: Option<Arc<DiscoveryRun>>,
    worker: Option<Worker>,
    last_finished: Option<Instant>,
    last_duration: Duration,
    completed_once: bool,
}

pub const UNAVAILABLE: Fault = Fault(StatusCode::SERVICE_UNAVAILABLE, "HarnessUnavailable");
pub const AUTH_REQUIRED: Fault = Fault(StatusCode::SERVICE_UNAVAILABLE, "HarnessAuthRequired");
pub const READ_ONLY: Fault = Fault(StatusCode::CONFLICT, "SessionReadOnly");
pub const UNSUPPORTED: Fault = Fault(StatusCode::NOT_IMPLEMENTED, "HarnessCapabilityUnsupported");
pub struct Host {
    program: PathBuf,
    args: Vec<String>,
    secret_env: Vec<String>,
    scanner: Option<scanner::Source>,
    health: RwLock<Health>,
    workers: Mutex<HashMap<String, Worker>>,
    pub(crate) gate: AsyncMutex<()>,
    catalog_gate: AsyncMutex<()>,
    pub(crate) probe_lock: AsyncRwLock<()>,
    discovery: Mutex<DiscoveryState>,
    catalog_locations: Mutex<HashSet<String>>,
    retired: AtomicBool,
}
struct Health {
    status: &'static str,
    caps: Value,
    discover: bool,
    features: HashSet<&'static str>,
}
impl Host {
    pub fn new(
        program: PathBuf,
        args: Vec<String>,
        secret_env: Vec<String>,
        scanner: Option<scanner::Source>,
    ) -> Self {
        Self {
            program,
            args,
            secret_env,
            scanner,
            workers: Default::default(),
            gate: Default::default(),
            catalog_gate: Default::default(),
            probe_lock: Default::default(),
            discovery: Default::default(),
            catalog_locations: Default::default(),
            retired: AtomicBool::new(false),
            health: RwLock::new(Health {
                status: "unavailable",
                caps: Value::Null,
                discover: false,
                features: Default::default(),
            }),
        }
    }
    #[cfg(test)]
    pub(crate) fn launch(&self) -> (&std::path::Path, &[String]) {
        (&self.program, &self.args)
    }
    pub fn descriptor(&self, e: &Entry) -> Value {
        let h = self.health.read().unwrap();
        let mut caps = vec![];
        if h.status == "ready" {
            caps.extend(["create", "permissions", "forms"]);
        }
        if h.discover {
            caps.push("discover");
        }
        if load(&h.caps) || feature(&h.caps, "resume") {
            caps.push("resume");
        }
        if h.caps["promptCapabilities"]["image"] == true {
            caps.push("images");
        }
        caps.extend(h.features.iter().copied());
        caps.sort_unstable();
        json!({"id":e.id,"name":e.name,"icon":e.icon,"status":h.status,"capabilities":caps})
    }
    pub fn forget(&self, sid: &str) {
        if let Some(w) = self.workers.lock().unwrap().remove(sid) {
            w.retire();
        }
    }
    pub fn retire(&self) {
        self.retired.store(true, Ordering::Release);
        if let Some(w) = self.discovery.lock().unwrap().worker.take() {
            w.retire();
        }
        for (_, w) in self.workers.lock().unwrap().drain() {
            w.retire();
        }
    }
    fn observe(&self, catalog: &Value) {
        let mut h = self.health.write().unwrap();
        if !catalog::choices(catalog, "mode").is_empty() {
            h.features.insert("agents");
        }
        if !catalog::choices(catalog, "model").is_empty() {
            h.features.insert("models");
        }
    }
    fn failure(&self, err: Fault) {
        self.health.write().unwrap().status = if err == AUTH_REQUIRED {
            "auth_required"
        } else {
            "unavailable"
        };
    }
    fn worker(&self, sid: &str) -> Option<Worker> {
        self.workers
            .lock()
            .unwrap()
            .get(sid)
            .filter(|w| w.alive())
            .cloned()
    }
    fn remember(&self, sid: &str, w: Worker) -> Api<()> {
        let mut workers = self.workers.lock().unwrap();
        if self.retired.load(Ordering::Acquire) {
            w.retire();
            return Err(UNAVAILABLE);
        }
        workers.insert(sid.into(), w);
        Ok(())
    }
    async fn worker_for(
        self: &Arc<Self>,
        g: &Gateway,
        cwd: Option<&std::path::Path>,
    ) -> Api<(Worker, Value)> {
        if self.retired.load(Ordering::Acquire) {
            return Err(UNAVAILABLE);
        }
        let w = Worker::spawn(g.clone(), self, cwd)
            .await
            .inspect_err(|e| self.failure(*e))?;
        let caps = w.initialize().await.inspect_err(|e| self.failure(*e))?;
        {
            let mut h = self.health.write().unwrap();
            h.caps = caps.clone();
            h.status = "ready";
        }
        if let Some(dir) = cwd.and_then(|p| p.to_str()) {
            let host = self.clone();
            let dir = dir.to_owned();
            let data = caps.clone();
            g.run(move |c| {
                let e = c
                    .entries()
                    .iter()
                    .find(|e| e.host.as_ref().is_some_and(|h| Arc::ptr_eq(h, &host)))
                    .ok_or(UNAVAILABLE)?;
                let id = e.id.clone();
                e.directory(&dir).ok_or(LOCATION)?;
                c.commit(|tx, _| {
                    workspace::initialized(tx, &id, &dir, &data)?;
                    catalog::persist(tx, &id, &dir, &data)
                })
            })
            .await?;
        }
        Ok((w, caps))
    }
}
fn load(c: &Value) -> bool {
    c["loadSession"] == true || feature(c, "load")
}
fn feature(c: &Value, key: &str) -> bool {
    c["sessionCapabilities"][key].is_object() || c["sessionCapabilities"][key] == true
}
fn host(e: &Entry) -> Api<&Arc<Host>> {
    e.host.as_ref().ok_or(UNSUPPORTED)
}
fn current(c: &Core, e: &Entry) -> Api<()> {
    let registered = c.scope(Some(&e.id))?;
    if !Arc::ptr_eq(host(&registered)?, host(e)?) {
        return Err(UNAVAILABLE);
    }
    Ok(())
}
pub async fn probe_all(g: &Gateway) {
    if let Ok(entries) = g.run(|c| Ok(c.entries().to_vec())).await {
        for e in entries {
            let Some(host) = e.host.clone() else { continue };
            let g = g.clone();
            tokio::spawn(async move {
                let Some((run, _)) = start_discovery(&g, &e) else {
                    return;
                };
                let mut rx = run.phase.subscribe();
                wait_phase(&mut rx, DiscoveryPhase::Initialized).await;
                if *rx.borrow_and_update() < DiscoveryPhase::FirstPage {
                    let _ = tokio::time::timeout(
                        Duration::from_millis(500),
                        wait_phase(&mut rx, DiscoveryPhase::FirstPage),
                    )
                    .await;
                }
                if host.health.read().unwrap().status == "ready" {
                    for dir in &e.roots {
                        if let Some(dir) = dir.to_str()
                            && let Err(failure) = warm_catalog(&g, &e, dir).await
                        {
                            tracing::warn!(harness = %e.id, tag = failure.1, "ACP startup catalog probe failed");
                        }
                    }
                }
            });
        }
    }
}

pub async fn warm_catalog(g: &Gateway, e: &Entry, dir: &str) -> Api<()> {
    let h = host(e)?;
    if h.catalog_locations.lock().unwrap().contains(dir) {
        return Ok(());
    }
    let _guard = h.catalog_gate.lock().await;
    if h.catalog_locations.lock().unwrap().contains(dir)
        || h.health.read().unwrap().status == "auth_required"
    {
        return Ok(());
    }
    let (w, caps) = h.worker_for(g, Some(std::path::Path::new(dir))).await?;
    let result = async {
        let generation = w.generation();
        let entry = e.clone();
        g.run(move |c| {
            current(c, &entry)?;
            c.bindings.insert(
                generation,
                Binding {
                    entry,
                    sid: String::new(),
                    native: None,
                    stage: Stage::Setup(vec![]),
                    cancelling: true,
                },
            );
            Ok(())
        })
        .await?;
        let probe_guard = h.probe_lock.write().await;
        let setup = w
            .setup(
                "session/new",
                workspace::setup_params(&caps, json!({"cwd":dir,"mcpServers":[]})),
            )
            .await
            .map_err(Failure::fault)?;
        let native = setup["sessionId"]
            .as_str()
            .filter(|s| !s.is_empty())
            .ok_or(UNAVAILABLE)?;
        let mut data = history::setup_record(&caps);
        data.as_object_mut()
            .unwrap()
            .extend(history::setup_record(&setup).as_object().unwrap().clone());
        let updates = take_catalog_updates(g, e, generation, native).await?;
        let entry = e.clone();
        let key = native.to_owned();
        let location = dir.to_owned();
        let initial = setup.clone();
        data = g
            .run(move |c| {
                current(c, &entry)?;
                c.commit(|tx, _| {
                    // Hold the probe write lock until discovery will ignore the probe.
                    tx.execute(
                        "INSERT OR IGNORE INTO tombstones VALUES(?,?)",
                        params![entry.id, key],
                    )?;
                    workspace::snapshot(tx, &entry.id, &location, &initial)?;
                    for update in &updates {
                        catalog::selection_update(&mut data, update);
                        workspace::snapshot(tx, &entry.id, &location, update)?;
                    }
                    Ok(data)
                })
            })
            .await?;
        drop(probe_guard);
        let choices = catalog::choices(&data, "model");
        let has_models = !choices.is_empty();
        let mut observed = data.clone();
        for (model, _) in choices {
            if !w.alive() {
                break;
            }
            if catalog::current(&data, "model") == Some(model.as_str()) {
                continue;
            }
            // Each response or buffered notification describes the selected model only.
            let reply = routes::model_update(&w, native, &observed, &model).await;
            if !w.alive() {
                break;
            }
            let updates = take_catalog_updates(g, e, generation, native).await?;
            for update in &updates {
                catalog::selection_update(&mut observed, update);
            }
            if let Ok(ref update) = reply
                && (update["sessionUpdate"] != "legacy_model_selection"
                    || !updates
                        .iter()
                        .any(|u| u["sessionUpdate"] == "config_option_update"))
            {
                catalog::selection_update(&mut observed, update);
            }
            if catalog::current(&observed, "model") == Some(model.as_str())
                && (reply.as_ref().is_ok_and(|u| u["configOptions"].is_array())
                    || updates.iter().any(|u| u["configOptions"].is_array()))
            {
                data["modelVariants"][model] = json!(catalog::advertised_variants(&observed));
            }
        }
        let entry = e.clone();
        let location = dir.to_owned();
        let inventory = data.clone();
        g.run(move |c| {
            current(c, &entry)?;
            c.commit(|tx, _| catalog::persist(tx, &entry.id, &location, &inventory))
        })
        .await?;
        h.observe(&data);
        if w.alive() {
            if has_models {
                h.catalog_locations.lock().unwrap().insert(dir.to_owned());
            }
            if feature(&caps, "delete") {
                w.setup("session/delete", json!({"sessionId":native}))
                    .await
                    .map_err(Failure::fault)?;
            } else if feature(&caps, "close") {
                w.setup("session/close", json!({"sessionId":native}))
                    .await
                    .map_err(Failure::fault)?;
            }
        }
        Ok(())
    }
    .await;
    w.retire();
    result
}

async fn take_catalog_updates(
    g: &Gateway,
    e: &Entry,
    generation: u64,
    native: &str,
) -> Api<Vec<Value>> {
    let entry = e.clone();
    let key = native.to_owned();
    g.run(move |c| {
        current(c, &entry)?;
        let b = c.bindings.get_mut(&generation).ok_or(UNAVAILABLE)?;
        let Stage::Setup(updates) = &mut b.stage else {
            return Err(INTERNAL);
        };
        b.native = Some(key.clone());
        Ok(std::mem::take(updates)
            .into_iter()
            .filter_map(|(native, update)| (native == key).then_some(update))
            .collect())
    })
    .await
}
pub async fn stop_project_workers(
    g: &Gateway,
    e: &Entry,
    sessions: Vec<(String, Option<String>, bool)>,
) -> Api<()> {
    let Some(h) = e.host.clone() else {
        return Ok(());
    };
    let workers = g
        .run(move |c| {
            let mut detached = vec![];
            for (sid, native, active) in sessions {
                if let Some(worker) = h.worker(&sid) {
                    let generation = worker.generation();
                    if let Err(failure) = bridge::cancel(c, generation) {
                        tracing::warn!(
                            tag = failure.1,
                            "Could not settle requests for deleted project"
                        );
                    }
                    c.bindings.remove(&generation);
                    h.workers.lock().unwrap().remove(&sid);
                    detached.push((worker, native, active));
                }
            }
            Ok(detached)
        })
        .await?;
    futures_util::future::join_all(workers.into_iter().map(
        |(worker, native, active)| async move {
            if let Some(native) = native
                && active
            {
                let _ = worker.notify("session/cancel", json!({"sessionId":native}));
                if worker
                    .capabilities()
                    .is_ok_and(|caps| feature(caps, "close"))
                {
                    let _ = worker
                        .setup("session/close", json!({"sessionId":native}))
                        .await;
                }
            }
            worker.shutdown().await;
        },
    ))
    .await;
    Ok(())
}
pub async fn delete_native_sessions(g: &Gateway, e: &Entry, sessions: Vec<String>) {
    let Some(h) = &e.host else {
        return;
    };
    let advertised = h.health.read().unwrap().caps.clone();
    if sessions.is_empty() || advertised.is_object() && !feature(&advertised, "delete") {
        return;
    }
    let cwd = e
        .roots
        .iter()
        .find(|path| path.is_dir())
        .map(PathBuf::as_path);
    let result = async {
        let worker = Worker::spawn(g.clone(), h, cwd).await?;
        let result = async {
            if feature(&worker.initialize().await?, "delete") {
                for native in sessions {
                    if let Err(failure) = worker.setup("session/delete", json!({"sessionId":native})).await {
                        tracing::warn!(harness = %e.id, tag = failure.fault().1, "Native project session deletion failed; session is hidden");
                    }
                }
            }
            Ok(())
        }.await;
        worker.retire();
        result
    }.await;
    if let Err(failure) = result {
        let Fault(_, tag) = failure;
        tracing::warn!(harness = %e.id, tag, "Native project session cleanup unavailable; sessions are hidden");
    }
}
async fn wait_phase(rx: &mut watch::Receiver<DiscoveryPhase>, target: DiscoveryPhase) {
    while *rx.borrow_and_update() < target {
        if rx.changed().await.is_err() {
            break;
        }
    }
}

fn launch_discovery(
    g: &Gateway,
    e: &Entry,
    state: &mut DiscoveryState,
) -> (Arc<DiscoveryRun>, bool) {
    if let Some(run) = &state.in_flight {
        return (run.clone(), state.completed_once);
    }
    let (phase, _) = watch::channel(DiscoveryPhase::Starting);
    let run = Arc::new(DiscoveryRun {
        phase,
        client_returned_early: AtomicBool::new(false),
    });
    state.in_flight = Some(run.clone());
    let was_warm = state.completed_once;
    let g = g.clone();
    let e = e.clone();
    let run_ref = run.clone();
    tokio::spawn(async move {
        run_discovery(g, e, run_ref).await;
    });
    (run, was_warm)
}

fn start_discovery(g: &Gateway, e: &Entry) -> Option<(Arc<DiscoveryRun>, bool)> {
    let h = e.host.as_ref()?;
    if h.retired.load(Ordering::Acquire) {
        return None;
    }
    let mut state = h.discovery.lock().unwrap();
    Some(launch_discovery(g, e, &mut state))
}

struct DiscoveryGuard {
    host: Arc<Host>,
    run: Arc<DiscoveryRun>,
    started: Instant,
    completed: bool,
}

impl Drop for DiscoveryGuard {
    fn drop(&mut self) {
        {
            let mut state = self.host.discovery.lock().unwrap();
            if state
                .in_flight
                .as_ref()
                .is_some_and(|current| Arc::ptr_eq(current, &self.run))
            {
                state.in_flight = None;
            }
            if let Some(w) = state.worker.take() {
                w.retire();
            }
            if self.completed && !self.host.retired.load(Ordering::Acquire) {
                state.last_finished = Some(Instant::now());
                state.last_duration = self.started.elapsed();
                state.completed_once = true;
            }
        }
        self.run.phase.send_replace(DiscoveryPhase::Done);
    }
}

pub async fn sync_sessions(g: &Gateway, e: Entry, root_list: bool) {
    let Some(h) = e.host.as_ref() else {
        return;
    };
    if h.retired.load(Ordering::Acquire) {
        return;
    }
    let (run, was_warm) = {
        let mut state = h.discovery.lock().unwrap();
        if !root_list {
            if state.completed_once {
                return;
            }
            launch_discovery(g, &e, &mut state)
        } else if let Some(run) = state.in_flight.clone() {
            (run, state.completed_once)
        } else {
            let cooldown = state
                .last_duration
                .saturating_mul(2)
                .clamp(MIN_DISCOVERY_COOLDOWN, MAX_DISCOVERY_COOLDOWN);
            if state.completed_once && state.last_finished.is_some_and(|t| t.elapsed() < cooldown) {
                return;
            }
            launch_discovery(g, &e, &mut state)
        }
    };

    let mut rx = run.phase.subscribe();
    if *rx.borrow_and_update() == DiscoveryPhase::Done {
        return;
    }
    if was_warm {
        let _ = tokio::time::timeout(
            WARM_DISCOVERY_WAIT,
            wait_phase(&mut rx, DiscoveryPhase::FirstPage),
        )
        .await;
    } else {
        let _ = tokio::time::timeout(
            INITIAL_DISCOVERY_WAIT,
            wait_phase(&mut rx, DiscoveryPhase::Done),
        )
        .await;
        if *rx.borrow_and_update() < DiscoveryPhase::FirstPage {
            let _ = tokio::time::timeout(
                COLD_FIRST_PAGE_EXTRA_WAIT,
                wait_phase(&mut rx, DiscoveryPhase::FirstPage),
            )
            .await;
        }
    }
    if *rx.borrow_and_update() < DiscoveryPhase::Done {
        run.client_returned_early.store(true, Ordering::Release);
    }
}

struct ImportBatchOptions {
    chunk_size: usize,
    can_load: bool,
    can_resume: bool,
}

async fn import_resolved_chunks(
    g: &Gateway,
    h: &Arc<Host>,
    e: &Entry,
    resolved: Vec<(scanner::Record, String)>,
    options: ImportBatchOptions,
    phase: &watch::Sender<DiscoveryPhase>,
    newest_root: &mut Option<(i64, String)>,
) -> bool {
    let mut iter = resolved.into_iter();
    loop {
        let chunk: Vec<_> = iter.by_ref().take(options.chunk_size).collect();
        if chunk.is_empty() {
            return true;
        }
        if h.retired.load(Ordering::Acquire) {
            return false;
        }
        let entry = e.clone();
        let _probe = h.probe_lock.read().await;
        let res = g
            .run(move |c| {
                current(c, &entry)?;
                c.commit(|tx, _| {
                    import_batch(tx, &entry, chunk, options.can_load, options.can_resume)
                })
            })
            .await;
        drop(_probe);
        match res {
            Ok(Some((ts, sid))) => {
                if newest_root.as_ref().is_none_or(|(best, _)| ts >= *best) {
                    *newest_root = Some((ts, sid));
                }
            }
            Ok(None) => {}
            Err(_) => return false,
        }
        if *phase.borrow() < DiscoveryPhase::FirstPage {
            phase.send_replace(DiscoveryPhase::FirstPage);
        }
        tokio::task::yield_now().await;
    }
}

async fn run_discovery(g: Gateway, e: Entry, run: Arc<DiscoveryRun>) {
    let Some(h) = e.host.clone() else {
        run.phase.send_replace(DiscoveryPhase::Done);
        return;
    };
    let mut guard = DiscoveryGuard {
        host: h.clone(),
        run: run.clone(),
        started: Instant::now(),
        completed: false,
    };
    let Ok((w, caps)) = h
        .worker_for(&g, e.roots.first().map(PathBuf::as_path))
        .await
    else {
        return;
    };
    {
        let mut state = h.discovery.lock().unwrap();
        if h.retired.load(Ordering::Acquire) {
            w.retire();
            return;
        }
        state.worker = Some(w.clone());
    }

    let list = feature(&caps, "list");
    let mut scan = !list && (h.scanner.is_some() || scanner::has_local_sessions(&e));
    let can_load = load(&caps);
    let can_resume = feature(&caps, "resume");
    h.health.write().unwrap().discover = list || scan;

    let entry = e.clone();
    let negotiated = caps.clone();
    if g.run(move |c| {
        current(c, &entry)?;
        c.db.execute(
            "UPDATE harnesses SET negotiated=? WHERE id=?",
            params![negotiated.to_string(), entry.id],
        )?;
        c.db.execute(
            "UPDATE harnesses SET descriptor=? WHERE id=?",
            params![entry.wire().to_string(), entry.id],
        )?;
        Ok(())
    })
    .await
    .is_err()
    {
        w.retire();
        return;
    }
    run.phase.send_replace(DiscoveryPhase::Initialized);

    let mut cwd_cache: HashMap<String, Option<String>> = HashMap::new();
    let mut newest_root: Option<(i64, String)> = None;
    let mut auth_failed = false;

    if list {
        let mut cursor = None;
        let mut seen = HashSet::new();
        let mut empty_pages = 0usize;
        loop {
            if h.retired.load(Ordering::Acquire) {
                break;
            }
            let mut args = json!({});
            if let Some(token) = cursor.take() {
                args["cursor"] = json!(token);
            }
            match w.setup("session/list", args).await {
                Ok(r) => {
                    let Some(sessions) = r["sessions"].as_array() else {
                        tracing::warn!(harness = %e.id, "ACP discovery returned invalid sessions list");
                        break;
                    };
                    let records: Vec<_> =
                        sessions.iter().filter_map(scanner::Record::from).collect();
                    let next_cursor = r["nextCursor"]
                        .as_str()
                        .filter(|s| !s.is_empty())
                        .map(str::to_owned);
                    if records.is_empty() {
                        empty_pages += 1;
                    } else {
                        empty_pages = 0;
                        let entry = e.clone();
                        let mut cache = std::mem::take(&mut cwd_cache);
                        let Ok((resolved, cache_out)) = tokio::task::spawn_blocking(move || {
                            let resolved = resolve_records(&entry, records, &mut cache);
                            (resolved, cache)
                        })
                        .await
                        else {
                            break;
                        };
                        cwd_cache = cache_out;
                        if !import_resolved_chunks(
                            &g,
                            &h,
                            &e,
                            resolved,
                            ImportBatchOptions {
                                chunk_size: DISCOVERY_CHUNK_LIST,
                                can_load,
                                can_resume,
                            },
                            &run.phase,
                            &mut newest_root,
                        )
                        .await
                        {
                            break;
                        }
                    }
                    if *run.phase.borrow() < DiscoveryPhase::FirstPage {
                        run.phase.send_replace(DiscoveryPhase::FirstPage);
                    }
                    if empty_pages >= 5 {
                        tracing::warn!(harness = %e.id, "ACP discovery stopped after consecutive empty pages");
                        break;
                    }
                    let Some(next) = next_cursor else {
                        break;
                    };
                    if !seen.insert(next.clone()) {
                        tracing::warn!(harness = %e.id, "ACP discovery repeated its cursor");
                        break;
                    }
                    cursor = Some(next);
                }
                Err(Failure::Unsupported) => {
                    scan = h.scanner.is_some() || scanner::has_local_sessions(&e);
                    h.health.write().unwrap().discover = scan;
                    break;
                }
                Err(Failure::Auth) => {
                    h.failure(AUTH_REQUIRED);
                    auth_failed = true;
                    break;
                }
                Err(f) => {
                    tracing::warn!(harness = %e.id, failure = ?f, "ACP discovery stopped");
                    break;
                }
            }
        }
    }

    w.retire();
    if let Some(worker) = h.discovery.lock().unwrap().worker.take() {
        worker.retire();
    }
    if auth_failed || h.retired.load(Ordering::Acquire) {
        return;
    }

    if scan {
        let entry = e.clone();
        if let Ok(Ok(scanned)) = tokio::task::spawn_blocking(move || match &host(&entry)?.scanner {
            Some(source) => source.scan(&entry),
            None => Ok(scanner::local_sessions(&entry)),
        })
        .await
        {
            let entry = e.clone();
            if let Ok((resolved, _)) = tokio::task::spawn_blocking(move || {
                let resolved = resolve_records(&entry, scanned, &mut cwd_cache);
                (resolved, cwd_cache)
            })
            .await
            {
                let _ = import_resolved_chunks(
                    &g,
                    &h,
                    &e,
                    resolved,
                    ImportBatchOptions {
                        chunk_size: DISCOVERY_CHUNK_SCAN,
                        can_load,
                        can_resume,
                    },
                    &run.phase,
                    &mut newest_root,
                )
                .await;
                if *run.phase.borrow() < DiscoveryPhase::FirstPage {
                    run.phase.send_replace(DiscoveryPhase::FirstPage);
                }
            }
        }
    }

    if h.retired.load(Ordering::Acquire) {
        return;
    }

    let entry = e.clone();
    let notify_sid = if run.client_returned_early.load(Ordering::Acquire) {
        newest_root.map(|(_, sid)| sid)
    } else {
        None
    };
    let finalized = g
        .run(move |c| {
            current(c, &entry)?;
            c.commit(|tx, out| {
                if !can_load {
                    let attached: Vec<String> = host(&entry)?
                        .workers
                        .lock()
                        .unwrap()
                        .iter()
                        .filter(|(_, w)| w.alive())
                        .map(|(sid, _)| sid.clone())
                        .collect();
                    tx.execute(
                        "UPDATE sessions SET read_only=1 WHERE harness_id=? AND native IS NOT NULL AND active IS NULL
                         AND NOT (? AND history) AND id NOT IN (SELECT value FROM json_each(?))",
                        params![entry.id, can_resume, json!(attached).to_string()],
                    )?;
                }
                tx.execute(
                    "UPDATE harnesses SET descriptor=? WHERE id=?",
                    params![entry.wire().to_string(), entry.id],
                )?;
                if let Some(sid) = notify_sid {
                    out.push(event("session.created", &entry.id, &sid, json!({})));
                }
                Ok(())
            })
        })
        .await;
    if finalized.is_ok() {
        guard.completed = true;
    }
}

pub struct Binding {
    sid: String,
    entry: Entry,
    native: Option<String>,
    stage: Stage,
    cancelling: bool,
}
enum Stage {
    Setup(Vec<(String, Value)>),
    Idle,
    Live(Box<Projection>),
}
fn publish(frames: Frames, e: &Entry, sid: &str, out: &mut Vec<Value>) {
    out.extend(
        frames
            .into_iter()
            .map(|(kind, data)| event(&kind, &e.id, sid, data)),
    );
}
fn notification(c: &mut Core, generation: u64, params: Value) -> Api<()> {
    let Some(mut b) = c.bindings.remove(&generation) else {
        return Ok(());
    };
    let native = params["sessionId"].as_str().ok_or(BAD)?;
    let u = &params["update"];
    let result =
        if b.native.as_deref().is_some_and(|n| n != native) || current(c, &b.entry).is_err() {
            Ok(())
        } else if let Stage::Setup(updates) = &mut b.stage {
            updates.push((native.into(), u.clone()));
            Ok(())
        } else {
            c.commit(|tx, out| {
                let mut frames = vec![];
                catalog::apply(tx, &b.sid, u, &mut frames)?;
                if let Stage::Live(p) = &mut b.stage {
                    let mut update = u.clone();
                    crate::files::capture_update(tx, &b.entry.id, &mut update)?;
                    p.apply(&update, &mut frames);
                    let catalog = catalog::for_session(tx, &b.sid)?;
                    if update["sessionUpdate"] == "usage_update" {
                        p.usage(&update, &catalog, &b.entry.id);
                    } else {
                        p.record_model(&catalog, &b.entry.id);
                    }
                    p.persist_dirty(tx, &b.sid)?;
                }
                publish(frames, &b.entry, &b.sid, out);
                Ok(())
            })
            .and_then(|_| {
                host(&b.entry)?.observe(&catalog::for_session(&c.db, &b.sid)?);
                Ok(())
            })
        };
    c.bindings.insert(generation, b);
    result
}
fn retired(c: &mut Core, generation: u64) {
    if bridge::cancel(c, generation).is_err() {
        tracing::error!(generation, "Could not settle interactive requests");
    }
    if let Some(b) = c.bindings.get(&generation) {
        if let Some(h) = &b.entry.host {
            let mut workers = h.workers.lock().unwrap();
            if workers
                .get(&b.sid)
                .is_some_and(|w| w.generation() == generation)
            {
                workers.remove(&b.sid);
            }
        }
        if !matches!(b.stage, Stage::Live(_)) {
            c.bindings.remove(&generation);
        }
    }
}
fn unified_diff(path: &str, old: &str, new: &str) -> String {
    use std::fmt::Write;
    let mut diff = format!(
        "--- a/{path}\n+++ b/{path}\n@@ -{},{} +{},{} @@\n",
        usize::from(!old.is_empty()),
        old.lines().count(),
        usize::from(!new.is_empty()),
        new.lines().count()
    );
    for (prefix, text) in [('-', old), ('+', new)] {
        for line in text.lines() {
            let _ = writeln!(diff, "{prefix}{line}");
        }
        if !text.is_empty() && !text.ends_with('\n') {
            diff.push_str("\\ No newline at end of file\n");
        }
    }
    diff
}
async fn bind(g: &Gateway, w: &Worker, e: Entry, sid: String, native: Option<String>) -> Api<()> {
    let generation = w.generation();
    g.run(move |c| {
        current(c, &e)?;
        c.bindings.insert(
            generation,
            Binding {
                entry: e,
                sid,
                native,
                cancelling: false,
                stage: Stage::Setup(vec![]),
            },
        );
        Ok(())
    })
    .await
}
fn complete_setup(
    c: &mut Core,
    generation: u64,
    native: &str,
    result: &Value,
    replayed: bool,
) -> Api<()> {
    let mut b = c.bindings.remove(&generation).ok_or(UNAVAILABLE)?;
    current(c, &b.entry)?;
    let Stage::Setup(pending) = std::mem::replace(&mut b.stage, Stage::Idle) else {
        return Err(INTERNAL);
    };
    b.native = Some(native.into());
    let mut updates: Vec<_> = pending
        .into_iter()
        .filter(|(n, _)| n == native)
        .map(|(_, u)| u)
        .collect();
    c.commit(|tx, _| {
        workspace::session_snapshot(tx, &b.sid, result)?;
        let mut catalog = catalog::for_session(tx, &b.sid)?;
        catalog
            .as_object_mut()
            .ok_or(INTERNAL)?
            .extend(history::setup_record(result).as_object().unwrap().clone());
        tx.execute(
            "UPDATE sessions SET read_only=0,catalog=? WHERE id=?",
            params![catalog.to_string(), b.sid],
        )?;
        if replayed {
            for update in &mut updates {
                crate::files::capture_update(tx, &b.entry.id, update)?;
            }
            reconcile(tx, &b.entry.id, &b.sid, history::replay(&updates))?;
        }
        for u in &updates {
            catalog::apply(tx, &b.sid, u, &mut vec![])?;
        }
        let inventory = catalog::for_session(tx, &b.sid)?;
        catalog::persist_for_session(tx, &b.sid, &inventory)?;
        if replayed {
            catalog::backfill_usage(tx, &b.sid, &b.entry.id)?;
        }
        Ok(())
    })?;
    host(&b.entry)?.observe(&catalog::for_session(&c.db, &b.sid)?);
    c.bindings.insert(generation, b);
    Ok(())
}

async fn attach(g: &Gateway, e: &Entry, sid: &str) -> Api<Worker> {
    if e.host.is_none() {
        let key = sid.to_owned();
        let entry = e.clone();
        g.run(move |c| crate::sessions::owned(&c.db, &entry, &key))
            .await?;
        return Err(UNSUPPORTED);
    }
    let h = host(e)?;
    let _lock = h.gate.lock().await;
    let key = sid.to_owned();
    let entry = e.clone();
    let (native, cwd, history) = g
        .run(move |c| {
            current(c, &entry)?;
            crate::sessions::owned(&c.db, &entry, &key)?;
            history::native(&c.db, &key)
        })
        .await?;
    if let Some(worker) = h.worker(sid) {
        return Ok(worker);
    }
    let key = sid.to_owned();
    let harness = e.id.clone();
    let (active, previous_model) = g
        .run(move |c| {
            let active = c.db.query_row(
                "SELECT active IS NOT NULL FROM sessions WHERE id=?",
                [&key],
                |r| r.get::<_, bool>(0),
            )?;
            let previous = catalog::selected_model(&catalog::for_session(&c.db, &key)?, &harness);
            Ok((active, previous))
        })
        .await?;
    if active {
        return Err(CONFLICT);
    }
    let (w, caps) = h.worker_for(g, Some(std::path::Path::new(&cwd))).await?;
    let method = if load(&caps) {
        Some("session/load")
    } else if feature(&caps, "resume") && history {
        Some("session/resume")
    } else {
        None
    };
    let result = if let Some(method) = method {
        bind(g, &w, e.clone(), sid.into(), Some(native.clone())).await?;
        let args =
            workspace::setup_params(&caps, json!({"sessionId":native,"cwd":cwd,"mcpServers":[]}));
        let mut result = w.setup(method, args.clone()).await;
        let mut replayed = method == "session/load";
        if matches!(result, Err(Failure::Unsupported))
            && replayed
            && history
            && feature(&caps, "resume")
        {
            replayed = false;
            bind(g, &w, e.clone(), sid.into(), Some(native.clone())).await?;
            result = w.setup("session/resume", args).await;
        }
        match result {
            Ok(result) => {
                let generation = w.generation();
                let native_id = native.clone();
                let key = sid.to_owned();
                let catalog = g
                    .run(move |c| {
                        complete_setup(c, generation, &native_id, &result, replayed)?;
                        catalog::for_session(&c.db, &key)
                    })
                    .await?;
                if let Some(previous) = previous_model
                    && previous["variant"].is_string()
                    && catalog::selected_model(&catalog, &e.id).as_ref() != Some(&previous)
                    && let Err(failure) =
                        routes::choose_model(g, &w, sid, &native, catalog, &previous).await
                {
                    tracing::debug!(harness = %e.id, tag = failure.1, "Could not restore ACP model variant");
                }
                h.remember(sid, w.clone())?;
                return Ok(w);
            }
            Err(Failure::Busy) if e.id == "codex" && !history => {
                w.retire();
                let entry = e.clone();
                let rows = tokio::task::spawn_blocking(move || {
                    scanner::busy_codex_history(&entry, &native, &cwd)
                })
                .await
                .map_err(|_| INTERNAL)?;
                if let Some(rows) = rows.filter(|rows| !rows.is_empty()) {
                    let sid = sid.to_owned();
                    let entry = e.clone();
                    g.run(move |c| {
                        current(c, &entry)?;
                        c.commit(|tx, _| reconcile(tx, &entry.id, &sid, rows))
                    })
                    .await?;
                }
                READ_ONLY
            }
            Err(Failure::Busy | Failure::Unsupported) => {
                w.retire();
                READ_ONLY
            }
            Err(f) => {
                w.retire();
                let err = f.fault();
                if matches!(f, Failure::Auth) {
                    h.failure(err);
                }
                tracing::warn!(harness = %e.id, method, failure = ?f, "ACP session setup failed");
                err
            }
        }
    } else {
        READ_ONLY
    };
    if result == READ_ONLY {
        let key = sid.to_owned();
        g.run(move |c| {
            c.db.execute("UPDATE sessions SET read_only=1 WHERE id=?", [key])?;
            Ok(())
        })
        .await?;
    }
    Err(result)
}
pub async fn hydrate(g: &Gateway, scope: &crate::http::Scope, sid: &str) -> Api<()> {
    let e = g.entry(scope).await?;
    if e.host.is_some() {
        match attach(g, &e, sid).await {
            Ok(_) => (),
            Err(f) if [READ_ONLY, UNAVAILABLE, AUTH_REQUIRED, CONFLICT].contains(&f) => (),
            Err(f) => return Err(f),
        }
    }
    Ok(())
}
