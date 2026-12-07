//! One child, one RPC namespace. Only the reader dispatches updates and replies,
//! so a reply cannot overtake the transaction for its preceding notification.
use super::{AUTH_REQUIRED, Host, READ_ONLY, UNAVAILABLE, UNSUPPORTED};
use crate::store::{Api, Fault, Gateway};
use futures_util::FutureExt;
use serde_json::{Value, json};
use std::{
    collections::HashMap,
    path::Path,
    process::Stdio,
    sync::{
        Arc, Mutex,
        atomic::{AtomicU64, Ordering},
    },
    time::Duration,
};
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader},
    process::Command,
    sync::{mpsc, oneshot, watch},
};

#[derive(Clone, Copy, Debug)]
pub enum Failure {
    Lost,
    Auth,
    Busy,
    Unsupported,
    Refused,
}
impl Failure {
    pub fn fault(self) -> Fault {
        match self {
            Self::Auth => AUTH_REQUIRED,
            Self::Busy => READ_ONLY,
            Self::Unsupported => UNSUPPORTED,
            _ => UNAVAILABLE,
        }
    }
    fn from_wire(e: &Value) -> Self {
        let message = e["message"].as_str().unwrap_or("").to_ascii_lowercase();
        match e["code"].as_i64() {
            Some(-32000) => Self::Auth,
            Some(-32601) => Self::Unsupported,
            _ if message.contains("authenticat") || message.contains("login required") => {
                Self::Auth
            }
            _ if e["data"]["reason"] == "thread_active_writer"
                || [
                    "busy",
                    "already in use",
                    "locked",
                    "another client",
                    "in use by another codex client",
                ]
                .iter()
                .any(|s| message.contains(s)) =>
            {
                Self::Busy
            }
            _ => Self::Refused,
        }
    }
}
type Answer = Result<Value, Failure>;
type Pending = Arc<Mutex<HashMap<u64, oneshot::Sender<Answer>>>>;
struct Handle {
    capabilities: std::sync::OnceLock<Value>,
    generation: u64,
    next: AtomicU64,
    pending: Pending,
    output: mpsc::UnboundedSender<Value>,
    stop: watch::Sender<bool>,
    interactions: watch::Sender<usize>,
    replay_progress: watch::Receiver<()>,
}
#[derive(Clone)]
pub struct Worker(Arc<Handle>);
impl Worker {
    pub fn capabilities(&self) -> Api<&Value> {
        self.0.capabilities.get().ok_or(UNAVAILABLE)
    }
    pub fn generation(&self) -> u64 {
        self.0.generation
    }
    pub fn alive(&self) -> bool {
        !self.0.output.is_closed() && !*self.0.stop.borrow()
    }
    pub fn retire(&self) {
        self.0.stop.send_replace(true);
    }
    pub async fn shutdown(&self) {
        self.retire();
        self.0.output.closed().await;
    }
    pub async fn spawn(g: Gateway, host: &Arc<Host>, cwd: Option<&Path>) -> Api<Self> {
        static GENERATION: AtomicU64 = AtomicU64::new(1);
        let generation = GENERATION.fetch_add(1, Ordering::Relaxed);
        let lookup = host.clone();
        let entry = g
            .run(move |c| {
                c.entries()
                    .iter()
                    .find(|e| e.host.as_ref().is_some_and(|h| Arc::ptr_eq(h, &lookup)))
                    .cloned()
                    .ok_or(UNAVAILABLE)
            })
            .await?;
        let location = cwd
            .map(Path::to_owned)
            .or_else(|| entry.roots.first().cloned());
        let mut cmd = Command::new(&host.program);
        cmd.args(&host.args)
            .kill_on_drop(true)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());
        for key in &host.secret_env {
            cmd.env_remove(key);
        }
        if let Some(dir) = cwd {
            let authorized = entry
                .directory(dir.to_str().ok_or(crate::store::LOCATION)?)
                .ok_or(crate::store::LOCATION)?;
            cmd.current_dir(authorized);
        }
        let mut child = cmd.spawn().map_err(|_| UNAVAILABLE)?;
        let mut stdin = child.stdin.take().unwrap();
        let stdout = child.stdout.take().unwrap();
        let mut stderr = child.stderr.take().unwrap();
        let stderr_task = tokio::spawn(async move {
            let mut buf = [0; 4096];
            while let Ok(count) = stderr.read(&mut buf).await {
                if count == 0 {
                    break;
                }
                tracing::debug!(generation, bytes = count, "ACP stderr (content redacted)");
            }
        });
        let (output, mut rx) = mpsc::unbounded_channel::<Value>();
        let (stop, mut stopped) = watch::channel(false);
        let pending: Pending = Default::default();
        let (interactions, _) = watch::channel(0usize);
        let (progress, replay_progress) = watch::channel(());
        let handle = Self(Arc::new(Handle {
            capabilities: Default::default(),
            generation,
            next: AtomicU64::new(1),
            pending: pending.clone(),
            output: output.clone(),
            stop,
            interactions: interactions.clone(),
            replay_progress,
        }));
        tokio::spawn(async move {
            let writer = async {
                while let Some(frame) = rx.recv().await {
                    let mut line = serde_json::to_vec(&frame).expect("JSON value");
                    line.push(b'\n');
                    if stdin.write_all(&line).await.is_err() || stdin.flush().await.is_err() {
                        break;
                    }
                }
            };
            let (exited, mut exit_notice) = watch::channel(false);
            let monitor = async {
                let _ = child.wait().await;
                exited.send_replace(true);
                std::future::pending::<()>().await
            };
            let reader = async {
                let mut lines = BufReader::new(stdout).lines();
                loop {
                    // Finish dispatching already-written replies after exit. A descendant
                    // holding an inherited pipe cannot keep this generation alive.
                    let next = if *exit_notice.borrow() {
                        lines.next_line().now_or_never().unwrap_or(Ok(None))
                    } else {
                        tokio::select! {biased; next=lines.next_line()=>next,_=exit_notice.changed()=>continue}
                    };
                    let Ok(Some(line)) = next else {
                        break;
                    };
                    let Ok(mut frame) = serde_json::from_str::<Value>(&line) else {
                        break;
                    };
                    if frame["jsonrpc"] != "2.0"
                        || frame.get("method").is_some_and(|m| {
                            !m.is_string()
                                || frame.get("result").is_some()
                                || frame.get("error").is_some()
                        })
                    {
                        break;
                    }
                    if let Some(method) = frame["method"].as_str() {
                        if let Some(id) = frame.get("id") {
                            if !(id.is_string() || id.is_number()) {
                                break;
                            }
                            if matches!(method, "session/request_permission" | "elicitation/create")
                            {
                                let key = id.clone();
                                let params = frame["params"].clone();
                                let global = params
                                    .get("requestId")
                                    .and_then(Value::as_u64)
                                    .is_some_and(|r| pending.lock().unwrap().contains_key(&r));
                                let context = (entry.clone(), location.clone(), global);
                                let permission = method == "session/request_permission";
                                match g
                                    .run(move |c| {
                                        super::bridge::ask(
                                            c, generation, key, params, permission, context,
                                        )
                                    })
                                    .await
                                {
                                    Ok(rx) => {
                                        let sender = output.clone();
                                        let key = id.clone();
                                        let interactions = interactions.clone();
                                        interactions.send_modify(|n| *n += 1);
                                        tokio::spawn(async move {
                                            if let Ok(result) = rx.await {
                                                let _=sender.send(json!({"jsonrpc":"2.0","id":key,"result":result}));
                                            }
                                            interactions.send_modify(|n| *n -= 1);
                                        });
                                    }
                                    Err(_) => {
                                        let _=output.send(json!({"jsonrpc":"2.0","id":id,"error":{"code":-32602,"message":"Invalid interactive request"}}));
                                    }
                                }
                            } else {
                                let _=output.send(json!({"jsonrpc":"2.0","id":id,"error":{"code":-32601,"message":"Unsupported client method"}}));
                            }
                        } else if method == "_claude/sdkMessage" {
                            if let Some(params) =
                                super::workspace::claude_inventory(&frame["params"])
                                && g.run(move |c| super::notification(c, generation, params))
                                    .await
                                    .is_err()
                            {
                                break;
                            }
                        } else if method == "session/update" {
                            let params = frame["params"].clone();
                            if params["sessionId"].as_str().is_none()
                                || params["update"]["sessionUpdate"].as_str().is_none()
                            {
                                break;
                            }
                            progress.send_replace(());
                            if g.run(move |c| super::notification(c, generation, params))
                                .await
                                .is_err()
                            {
                                break;
                            }
                        }
                    } else {
                        let Some(id) = frame["id"].as_u64() else {
                            break;
                        };
                        let Some(obj) = frame.as_object_mut() else {
                            break;
                        };
                        let answer = match (obj.remove("result"), obj.remove("error")) {
                            (Some(v), None) => Ok(v),
                            (None, Some(e)) if e["code"].is_i64() && e["message"].is_string() => {
                                Err(Failure::from_wire(&e))
                            }
                            _ => break,
                        };
                        let Some(tx) = pending.lock().unwrap().remove(&id) else {
                            break;
                        };
                        let _ = tx.send(answer);
                    }
                }
            };
            tokio::select! {biased; _=reader=>(),_=monitor=>(),_=stopped.changed()=>(),_=writer=>()}
            let _ = child.kill().await;
            stderr_task.abort();
            drop(rx);
            // Wake RPC waiters only after all preceding notifications were handled.
            pending.lock().unwrap().clear();
            let _ = g
                .run(move |c| {
                    super::retired(c, generation);
                    Ok(())
                })
                .await;
        });
        Ok(handle)
    }
    pub fn notify(&self, method: &str, params: Value) -> Api<()> {
        self.0
            .output
            .send(json!({"jsonrpc":"2.0","method":method,"params":params}))
            .map_err(|_| UNAVAILABLE)
    }
    pub fn request(
        &self,
        method: &str,
        params: Value,
    ) -> Result<oneshot::Receiver<Answer>, Failure> {
        let id = self.0.next.fetch_add(1, Ordering::Relaxed);
        let (tx, rx) = oneshot::channel();
        self.0.pending.lock().unwrap().insert(id, tx);
        if self
            .0
            .output
            .send(json!({"jsonrpc":"2.0","id":id,"method":method,"params":params}))
            .is_err()
        {
            self.0.pending.lock().unwrap().remove(&id);
            return Err(Failure::Lost);
        }
        Ok(rx)
    }
    pub async fn setup(&self, method: &str, params: Value) -> Answer {
        let mut rx = self.request(method, params)?;
        let mut interactions = self.0.interactions.subscribe();
        let mut replay = self.0.replay_progress.clone();
        replay.borrow_and_update();
        let timeout = match method {
            "session/list" => Duration::from_secs(120),
            "initialize" => Duration::from_secs(30),
            _ => Duration::from_secs(10),
        };
        // Keep an inactivity deadline scaled to the call. Replaying a large transcript
        // and waiting for human input are both evidence that the worker is still alive.
        loop {
            let waiting = *interactions.borrow_and_update() > 0;
            tokio::select! {
                reply=&mut rx=>return reply.unwrap_or(Err(Failure::Lost)),
                _=interactions.changed()=>continue,
                _=replay.changed(),if method=="session/load"=>continue,
                _=tokio::time::sleep(timeout),if !waiting=>{
                    self.retire();return Err(Failure::Lost);
                }
            }
        }
    }
    pub async fn initialize(&self) -> Api<Value> {
        let r=self.setup("initialize",json!({"protocolVersion":1,"clientCapabilities":{"elicitation":{"form":{},"url":{}}},"clientInfo":{"name":"linebreak","version":env!("CARGO_PKG_VERSION")}})).await.map_err(Failure::fault)?;
        if r["protocolVersion"] != 1 || !r["agentCapabilities"].is_object() {
            self.retire();
            return Err(UNAVAILABLE);
        }
        let mut capabilities = r["agentCapabilities"].clone();
        for key in ["cc.linebreak/catalog", "claudeCode"] {
            if let Some(value) = r["_meta"].get(key) {
                if !capabilities["_meta"].is_object() {
                    capabilities["_meta"] = json!({});
                }
                capabilities["_meta"][key] = value.clone();
            }
        }
        self.0
            .capabilities
            .set(capabilities.clone())
            .map_err(|_| UNAVAILABLE)?;
        Ok(capabilities)
    }
}
