use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use futures_util::future::join_all;
use reqwest::{Client, Method, RequestBuilder, Response};
use rusqlite::Connection;
use serde_json::{Value, json};
use std::{
    fs,
    io::{BufRead, BufReader},
    path::{Path, PathBuf},
    process::{Child, ChildStderr, Command, Stdio},
    time::Duration,
};
use tempfile::TempDir;
use tokio::time::{Instant, timeout};

#[path = "control/suite.rs"]
mod control;
#[path = "projects/suite.rs"]
mod projects;

const WATCHDOG: Duration = Duration::from_millis(4500);
const IDLE: Duration = Duration::from_secs(45);
const BIN: &str = env!("CARGO_BIN_EXE_linebreak");
const AUTH: &str = "[auth.basic]\nusername='mobile'\npassword_env='LB_TEST_PASSWORD'\n[auth.bearer]\ntoken_env='LB_TEST_BEARER'\n";
const MOCK: &str = "[harnesses.mock]\nworkspace_roots=['work']\ndisplay_order=1\n";
const OTHER: &str =
    "[harnesses.other]\ncommand='/bin/true'\nworkspace_roots=['work']\ndisplay_order=0\n";
struct Fixture {
    dir: TempDir,
}
impl Fixture {
    fn new() -> Self {
        let scratch = Path::new(env!("CARGO_MANIFEST_DIR")).join("target");
        fs::create_dir_all(&scratch).unwrap();
        let dir = tempfile::tempdir_in(scratch).unwrap();
        fs::create_dir_all(dir.path().join("work/sub")).unwrap();
        Self { dir }
    }
    fn config(&self) -> PathBuf {
        self.dir.path().join("config.toml")
    }
    fn write(&self, auth: &str, harness: &str, url: &str) {
        fs::write(
            self.config(),
            format!(
                "[server]\nlisten='127.0.0.1:0'\ndata_dir='db'\nurls=['{url}']\n{auth}{harness}"
            ),
        )
        .unwrap();
    }
    fn command(&self) -> Command {
        let mut cmd = Command::new(BIN);
        cmd.arg("--config")
            .arg(self.config())
            .current_dir(self.dir.path())
            .env("PATH", self.dir.path()) // isolate detection from the operator's installed adapters
            .env("LB_TEST_PASSWORD", "unit password")
            .env("LB_TEST_BEARER", "bear")
            .env("LINEBREAK_NO_UPDATE_CHECK", "1")
            .env_remove("LINEBREAK_REMOTE_CONTROL")
            .env("TOKIO_WORKER_THREADS", "1")
            .env("HOME", self.dir.path())
            .env_remove("XDG_CONFIG_HOME")
            .env_remove("XDG_DATA_HOME")
            .env_remove("CLAUDE_CONFIG_DIR")
            .env_remove("ANTHROPIC_API_KEY")
            .env_remove("ANTHROPIC_AUTH_TOKEN")
            .env_remove("CLAUDE_CODE_OAUTH_TOKEN")
            .env("CODEX_HOME", self.dir.path().join("codex"));
        let ca = self.dir.path().join("ca.pem");
        if ca.exists() {
            cmd.env("SSL_CERT_FILE", ca);
        }
        cmd
    }
    fn db(&self) -> Connection {
        Connection::open(self.dir.path().join("db/linebreak.sqlite3")).unwrap()
    }
    fn start(&self, mock: bool) -> Server {
        self.start_command(self.command(), mock)
    }
    fn start_command(&self, mut cmd: Command, mock: bool) -> Server {
        if mock {
            cmd.arg("--enable-mock");
        }
        let mut child = cmd.arg("serve").stderr(Stdio::piped()).spawn().unwrap();
        let mut logs = BufReader::new(child.stderr.take().unwrap());
        let addr = loop {
            let mut line = String::new();
            assert!(
                logs.read_line(&mut line).unwrap() > 0,
                "gateway exited during startup"
            );
            if let Some((_, addr)) = line.split_once("address=") {
                break addr.trim().to_owned();
            }
        };
        Server {
            child,
            logs,
            base: format!("http://{addr}"),
            client: Client::builder().no_proxy().build().unwrap(),
        }
    }
    fn pair(&self) -> String {
        let out = self
            .command()
            .env_remove("COLUMNS")
            .args(["pair", "--name", "Desk", "--ttl", "300"])
            .output()
            .unwrap();
        assert!(out.status.success());
        let stdout = String::from_utf8(out.stdout).unwrap();
        assert!(stdout.contains('█') && !stdout.contains('\x1b'));
        let b64 = stdout
            .lines()
            .find_map(|line| line.strip_prefix("https://linebreak.cc/pair#"))
            .unwrap();
        let value: Value = serde_json::from_slice(&URL_SAFE_NO_PAD.decode(b64).unwrap()).unwrap();
        assert_eq!(value["name"], "Desk");
        assert!(!value["urls"].as_array().unwrap().is_empty());
        value["code"].as_str().unwrap().into()
    }
    fn root(&self) -> String {
        self.dir.path().join("work").display().to_string()
    }
}
struct Server {
    child: Child,
    logs: BufReader<ChildStderr>,
    base: String,
    client: Client,
}
impl Drop for Server {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}
impl Server {
    fn raw(&self, method: Method, path: &str) -> RequestBuilder {
        self.client.request(method, format!("{}{path}", self.base))
    }
    fn req(&self, method: Method, path: &str) -> RequestBuilder {
        self.raw(method, path)
            .bearer_auth("bear")
            .header("X-LiNEBREAK-Harness", "mock")
    }
    fn get(&self, path: &str) -> RequestBuilder {
        self.req(Method::GET, path)
    }
    fn create(&self, sid: &str, dir: &str) -> RequestBuilder {
        self.req(Method::POST, "/api/session")
            .json(&json!({"id":sid,"location":{"directory":dir}}))
    }
    fn prompt(&self) -> RequestBuilder {
        self.req(Method::POST, "/api/session/ses_one/prompt").json(
            &json!({"id":"msg_input","text":"hello 世界","metadata":{"displayText":"hello 世界"}}),
        )
    }
    fn reload(&mut self, expected: &str) {
        assert!(
            Command::new("kill")
                .args(["-HUP", &self.child.id().to_string()])
                .status()
                .unwrap()
                .success()
        );
        let mut line = String::new();
        assert!(self.logs.read_line(&mut line).unwrap() > 0);
        assert!(line.contains(expected), "{line}");
    }
}
async fn status(req: RequestBuilder, code: u16) -> Response {
    let res = req.send().await.unwrap();
    assert_eq!(res.status().as_u16(), code);
    res
}
async fn json_body(req: RequestBuilder) -> Value {
    status(req, 200).await.json().await.unwrap()
}
struct Feed {
    response: Response,
    buffer: String,
}
impl Feed {
    async fn connect(s: &Server) -> Self {
        let res = status(
            s.get("/api/event").header("accept", "text/event-stream"),
            200,
        )
        .await;
        assert_eq!(res.headers()["content-type"], "text/event-stream");
        let mut feed = Self {
            response: res,
            buffer: String::new(),
        };
        assert_eq!(feed.frame().await, "data: {\"type\":\"server.connected\"}");
        feed
    }
    async fn frame(&mut self) -> String {
        loop {
            if let Some(n) = self.buffer.find("\n\n") {
                let rest = self.buffer.split_off(n + 2);
                let frame = std::mem::replace(&mut self.buffer, rest);
                return frame[..n].into();
            }
            let bytes = timeout(IDLE, self.response.chunk())
                .await
                .unwrap()
                .unwrap()
                .expect("stream closed");
            self.buffer.push_str(std::str::from_utf8(&bytes).unwrap());
        }
    }
}

#[tokio::test]
async fn prompt_stream_and_durable_rehydration() {
    let f = Fixture::new();
    f.write(AUTH, MOCK, "http://desk.test");
    let s = f.start(false);
    let list = json_body(s.get("/api/harnesses")).await;
    assert_eq!(list["data"][0]["id"], "mock");
    assert_eq!(list["data"][0]["status"], "ready");
    assert_eq!(
        json_body(s.get("/api/project")).await[0]["canonical"],
        f.root()
    );
    let mut feed = timeout(WATCHDOG, Feed::connect(&s)).await.unwrap();
    let created = json_body(s.create("ses_one", &f.root())).await;
    assert_eq!(json_body(s.create("ses_one", &f.root())).await, created);
    status(s.create("ses_one", &format!("{}/sub", f.root())), 409).await;
    let (a, b) = tokio::join!(status(s.prompt(), 204), status(s.prompt(), 204));
    drop((a, b));
    let mut kinds = vec![];
    let mut text = String::new();
    let mut mid = String::new();
    let mut part = String::new();
    let db = f.db();
    loop {
        let frame = feed.frame().await;
        let v: Value = serde_json::from_str(frame.strip_prefix("data: ").unwrap()).unwrap();
        let kind = v["type"].as_str().unwrap();
        let d = &v["data"];
        assert!(v.get("_tag").is_none());
        assert_eq!(d["harnessID"], "mock");
        assert_eq!(d["sessionID"], "ses_one");
        if kind == "session.execution.started" {
            assert_eq!(d["userMessageID"], "msg_input");
        }
        if kind == "session.step.started" {
            mid = d["assistantMessageID"].as_str().unwrap().into();
        }
        if kind.starts_with("session.text.") {
            assert_eq!(d["assistantMessageID"], mid);
            assert_eq!(d["ordinal"], 0);
            if kind.ends_with("started") {
                part = d["partID"].as_str().unwrap().into();
            }
            assert_eq!(d["partID"], part);
            if kind.ends_with("delta") {
                text.push_str(d["delta"].as_str().unwrap());
                let committed: String = db
                    .query_row("SELECT text FROM parts WHERE id=?", [&part], |r| r.get(0))
                    .unwrap();
                assert!(committed.starts_with(&text));
            }
            if kind.ends_with("ended") {
                assert_eq!(d["text"], text);
            }
        }
        kinds.push(kind.to_owned());
        if kind == "session.execution.succeeded" {
            break;
        }
    }
    assert_eq!(
        kinds,
        [
            "session.created",
            "session.execution.started",
            "session.step.started",
            "session.text.started",
            "session.text.delta",
            "session.text.delta",
            "session.text.delta",
            "session.text.ended",
            "session.step.streamed",
            "session.step.ended",
            "session.execution.succeeded"
        ]
    );
    assert_eq!(text, "Echo: hello 世界");
    drop(feed);
    drop(s);
    let s = f.start(false);
    let _feed = Feed::connect(&s).await;
    status(s.prompt(), 204).await;
    let rows = json_body(s.get("/api/session/ses_one/message?order=desc")).await;
    assert_eq!(rows["data"].as_array().unwrap().len(), 3);
    assert_eq!(rows["data"][0]["outcome"], "succeeded");
    assert_eq!(rows["data"][2]["id"], "msg_input");
    let assistant = &rows["data"][1];
    assert_eq!(assistant["id"], mid);
    assert_eq!(assistant["content"][0]["id"], part);
    assert_eq!(assistant["content"][0]["text"], text);
    assert_eq!(
        json_body(s.get(&format!("/api/session/ses_one/message/{mid}"))).await["data"],
        *assistant
    );
    assert_eq!(
        json_body(s.get("/api/session/active")).await,
        json!({"data":{}})
    );
    let page = json_body(s.get("/api/session/ses_one/message?limit=1&order=desc")).await;
    let next = page["cursor"]["next"].as_str().unwrap();
    assert_eq!(
        json_body(
            s.get("/api/session/ses_one/message")
                .query(&[("cursor", next), ("limit", "1")])
        )
        .await["data"][0],
        *assistant
    );
}
#[tokio::test]
async fn sse_watchdogs() {
    let f = Fixture::new();
    f.write(AUTH, "", "http://desk.test");
    let s = f.start(false);
    let start = Instant::now();
    let mut feed = timeout(WATCHDOG, Feed::connect(&s))
        .await
        .expect("first line missed Android watchdog");
    let frame = timeout(IDLE, feed.frame()).await.unwrap();
    assert_eq!(frame, ": heartbeat");
    assert!(start.elapsed() >= Duration::from_secs(15));
}
#[tokio::test]
async fn scoped_crud_and_paging() {
    let f = Fixture::new();
    f.write(AUTH, &format!("{MOCK}{OTHER}"), "http://desk.test");
    let s = f.start(false);
    assert_eq!(
        json_body(s.get("/api/harnesses")).await["data"][0]["id"],
        "other"
    );
    let bare = s.raw(Method::GET, "/api/session").bearer_auth("bear");
    assert_eq!(
        status(bare, 400).await.json::<Value>().await.unwrap()["_tag"],
        "HarnessRequired"
    );
    status(
        s.get("/api/session").header("x-linebreak-harness", "mock"),
        400,
    )
    .await;
    for (v, code) in [("mock,other", 400), ("unknown", 404)] {
        status(
            s.raw(Method::GET, "/api/session")
                .bearer_auth("bear")
                .header("x-linebreak-harness", v),
            code,
        )
        .await;
    }
    assert_eq!(
        json_body(
            s.get("/api/agent")
                .query(&[("location[directory]", f.root())])
        )
        .await["data"][0]["id"],
        "build"
    );
    assert_eq!(
        json_body(s.get("/api/model")).await["data"][0],
        json_body(s.get("/api/model/default")).await["data"]
    );
    status(
        s.get("/api/model").query(&[("location[directory]", "/")]),
        404,
    )
    .await;
    for sid in ["ses_a", "ses_b"] {
        status(s.create(sid, &f.root()), 200).await;
    }
    let foreign = |method, path| {
        s.raw(method, path)
            .bearer_auth("bear")
            .header("x-linebreak-harness", "other")
    };
    let path = "/api/session/ses_a";
    status(foreign(Method::GET, path), 404).await;
    status(
        foreign(Method::PATCH, path).json(&json!({"title":"foreign"})),
        404,
    )
    .await;
    status(foreign(Method::DELETE, path), 404).await;
    status(
        foreign(Method::POST, "/api/session/ses_a/prompt").json(&json!({"id":"m","text":"hi"})),
        404,
    )
    .await;
    status(
        foreign(Method::POST, "/api/session")
            .json(&json!({"id":"ses_a","location":{"directory":f.root()}})),
        409,
    )
    .await;
    let page =
        json_body(s.get("/api/session?parentID=null&archived=false&order=desc&limit=1&search=New"))
            .await;
    let next = page["cursor"]["next"].as_str().unwrap();
    let rest = json_body(
        s.get("/api/session")
            .query(&[("limit", "1"), ("cursor", next)]),
    )
    .await;
    assert_ne!(page["data"][0]["id"], rest["data"][0]["id"]);
    assert!(rest["cursor"].is_null());
    status(
        s.get("/api/session")
            .query(&[("cursor", next), ("archived", "true")]),
        400,
    )
    .await;
    status(
        foreign(Method::GET, "/api/session").query(&[("cursor", next)]),
        400,
    )
    .await;
    status(
        s.req(Method::PATCH, path)
            .json(&json!({"title":"Renamed","archived":true})),
        204,
    )
    .await;
    let archived = json_body(s.get("/api/session?archived=true&search=Renamed")).await;
    assert_eq!(archived["data"][0]["id"], "ses_a");
    for idle in [20, 10] {
        status(
            s.req(Method::POST, "/api/session/ses_a/view")
                .json(&json!({"idle":idle})),
            204,
        )
        .await;
    }
    assert_eq!(json_body(s.get(path)).await["data"]["time"]["viewed"], 20);
    status(s.req(Method::DELETE, path), 204).await;
    status(s.get(path), 404).await;
}
#[test]
fn pairing_qr_respects_columns_and_force_flag() {
    let f = Fixture::new();
    f.write(AUTH, "", "http://192.168.100.100:4097");
    for (columns, force, renders) in [(54, false, false), (55, false, true), (54, true, true)] {
        let mut cmd = f.command();
        cmd.arg("pair").env("COLUMNS", columns.to_string());
        if force {
            cmd.arg("--qr");
        }
        let output = cmd.output().unwrap();
        assert!(output.status.success());
        let stdout = String::from_utf8(output.stdout).unwrap();
        let (_, pairing_output) = stdout.split_once("https://linebreak.cc/pair#").unwrap();
        let (fragment, display) = pairing_output.split_once("\n\n").unwrap();
        assert!(stdout.contains("LiNEBREAK pairing"));
        let payload: Value =
            serde_json::from_slice(&URL_SAFE_NO_PAD.decode(fragment).unwrap()).unwrap();
        assert!(payload.get("name").is_none());
        assert_eq!(
            URL_SAFE_NO_PAD
                .decode(payload["code"].as_str().unwrap())
                .unwrap()
                .len(),
            16
        );
        if renders {
            assert_eq!(display.lines().count(), 28);
            assert!(display.lines().all(|row| row.chars().count() == 55));
            assert!(display.contains('█') && !display.contains('\x1b'));
        } else {
            assert_eq!(
                display,
                "Terminal is 54 cols wide (QR needs 55 cols) — zoom out or copy the link above.\n"
            );
        }
    }
}
#[tokio::test]
async fn pair_cli_race_expiry_and_revocation() {
    let f = Fixture::new();
    f.write(AUTH, "", "http://desk.test");
    let s = f.start(true);
    let code = f.pair();
    let path = format!("/auth/connect/{code}");
    status(s.raw(Method::HEAD, &path), 400).await;
    status(s.raw(Method::GET, &format!("{path}?unexpected")), 400).await;
    status(s.raw(Method::GET, &path).body("unexpected"), 400).await;
    let results = join_all((0..4).map(|_| s.raw(Method::GET, &path).send())).await;
    let mut credentials = None;
    for res in results {
        let res = res.unwrap();
        if res.status() == 200 {
            assert!(credentials.is_none());
            assert_eq!(res.headers()["cache-control"], "no-store");
            credentials = Some(res.json::<Value>().await.unwrap());
        } else {
            assert_eq!(res.status(), 401);
        }
    }
    let cred = credentials.unwrap();
    assert_eq!(cred["username"], "mobile");
    assert_eq!(cred["device"]["name"], "Desk");
    let token = cred["token"].as_str().unwrap();
    assert_eq!(URL_SAFE_NO_PAD.decode(token).unwrap().len(), 32);
    status(
        s.raw(Method::GET, "/api/info")
            .basic_auth("mobile", Some(token)),
        200,
    )
    .await;
    status(
        s.raw(Method::GET, "/api/info")
            .basic_auth("wrong", Some(token)),
        401,
    )
    .await;
    status(s.raw(Method::GET, &path), 401).await;
    status(s.raw(Method::GET, "/auth/connect/bad!"), 401).await;
    let old = f.pair();
    let db = f.db();
    db.execute("UPDATE pairing SET expires=0", []).unwrap();
    status(s.raw(Method::GET, &format!("/auth/connect/{old}")), 401).await;
    assert_eq!(
        db.query_row("PRAGMA journal_mode", [], |r| r.get::<_, String>(0))
            .unwrap(),
        "wal"
    );
    drop(s);
    f.write("", "", "http://desk.test");
    let s = f.start(false);
    status(
        s.raw(Method::GET, "/api/info")
            .basic_auth("mobile", Some(token)),
        200,
    )
    .await;
    db.execute("UPDATE credentials SET revoked=1", []).unwrap();
    status(
        s.raw(Method::GET, "/api/info")
            .basic_auth("mobile", Some(token)),
        401,
    )
    .await;
    drop(s);
    assert!(!f.command().arg("serve").output().unwrap().status.success());
}
#[tokio::test]
async fn auth_discovery_exclusions_and_reload() {
    let f = Fixture::new();
    f.write(AUTH, "", "http://desk.test");
    let mut s = f.start(false);
    assert_eq!(json_body(s.get("/api/harnesses")).await, json!({"data":[]}));
    for path in [
        "/api/info",
        "/api/harnesses",
        "/api/session",
        "/api/event",
        "/unknown",
    ] {
        status(s.raw(Method::GET, path), 401).await;
    }
    let res = status(
        s.raw(Method::GET, "/api/info")
            .basic_auth("mobile", Some("unit password"))
            .header("X-Linebreak-Op", "op1")
            .header("X-Linebreak-Req", "req1")
            .header("X-Linebreak-Attempt", "2")
            .header("X-Linebreak-Capabilities", "experimental-media-uri"),
        200,
    )
    .await;
    assert_eq!(res.headers()["x-linebreak-op"], "op1");
    assert_eq!(
        res.json::<Value>().await.unwrap()["paths"]["tmp"],
        "/tmp/linebreak"
    );
    for path in [
        "/openapi.json",
        "/api/experimental/voice/models",
        "/api/experimental/client-mcp",
    ] {
        status(s.raw(Method::GET, path), 404).await;
        status(s.get(path), 404).await;
    }
    status(s.raw(Method::POST, "/api/experimental/voice/session"), 404).await;
    f.write("", MOCK, "http://next.test");
    s.reload("reload rejected");
    assert_eq!(
        json_body(s.get("/api/info")).await["urls"][0],
        "http://desk.test"
    );
    f.write(
        "[auth.basic]\nusername='new'\npassword_env='LB_TEST_PASSWORD'\n",
        MOCK,
        "http://next.test",
    );
    s.reload("configuration reloaded");
    status(s.get("/api/info"), 401).await;
    let new_get = |path| {
        s.raw(Method::GET, path)
            .basic_auth("new", Some("unit password"))
    };
    assert_eq!(
        json_body(new_get("/api/info")).await["urls"][0],
        "http://next.test"
    );
    assert_eq!(
        json_body(new_get("/api/harnesses")).await["data"][0]["id"],
        "mock"
    );
    assert_eq!(
        json_body(new_get("/api/project")).await[0]["canonical"],
        f.root()
    );
    drop(s);
    f.write(AUTH, "", "http://desk.test");
    let s = f.start(true);
    assert_eq!(
        json_body(s.get("/api/harnesses")).await["data"][0]["id"],
        "mock"
    );
}

#[test]
fn cli_help_version_and_link_only_output() {
    let f = Fixture::new();
    f.write(AUTH, "", "http://desk.test");
    let run = |args: &[&str]| {
        let out = f
            .command()
            .env("NO_COLOR", "1")
            .args(args)
            .output()
            .unwrap();
        assert!(out.status.success());
        let text = String::from_utf8(out.stdout).unwrap();
        assert!(!text.contains('\x1b'));
        text
    };
    assert_eq!(run(&[]), run(&["help"]));
    assert_eq!(run(&["service"]), run(&["help", "service"]));
    assert_eq!(run(&["config"]), run(&["help", "config"]));
    let service = run(&["help", "service"]);
    for fragment in [
        "install",
        "uninstall",
        "status",
        "start",
        "stop",
        "restart",
        "reload",
        "enable",
        "disable",
        "logs",
        "-n, --lines <N>",
        "-f, --follow",
        "Examples",
        "Global options",
    ] {
        assert!(
            service.contains(fragment),
            "missing {fragment} in {service}"
        );
    }
    let pair = run(&["help", "pair"]);
    for fragment in [
        "--name <LABEL>",
        "hostname",
        "--no-qr",
        "--ttl <SECS>",
        "300",
        "--qr",
    ] {
        assert!(pair.contains(fragment), "missing {fragment} in {pair}");
    }
    for path in [
        &["serve"][..],
        &["status"],
        &["harnesses"],
        &["help"],
        &["version"],
        &["config", "check"],
        &["service", "logs"],
    ] {
        let args = ["help"]
            .into_iter()
            .chain(path.iter().copied())
            .collect::<Vec<_>>();
        let help = run(&args);
        assert!(help.contains("Examples") && help.contains("Global options"));
    }
    assert!(run(&["--color=always", "version"]).contains("V2 HTTP/SSE · ACP v1"));
    let json: Value = serde_json::from_str(&run(&["version", "--json"])).unwrap();
    assert_eq!(json["version"], env!("CARGO_PKG_VERSION"));
    assert_eq!(json["protocol"], "V2 HTTP/SSE · ACP v1");
    assert!(
        serde_json::from_str::<Value>(&run(&["config", "check", "--json"])).unwrap()["valid"]
            == true
    );
    let link_only = run(&["pair", "--no-qr"]);
    assert_eq!(link_only.lines().count(), 1);
    assert!(link_only.starts_with("https://linebreak.cc/pair#"));
    let pairing: Value = serde_json::from_str(&run(&["pair", "--json"])).unwrap();
    assert_eq!(pairing["ttlSeconds"], 300);
    assert!(
        pairing["link"]
            .as_str()
            .unwrap()
            .starts_with("https://linebreak.cc/pair#")
    );
}

#[tokio::test]
async fn service_cli_uses_user_systemctl_and_formats_structured_output() {
    use std::os::unix::fs::PermissionsExt;
    let f = Fixture::new();
    f.write(AUTH, "", "http://desk.test");
    let gateway = f.start(true);
    let config = fs::read_to_string(f.config()).unwrap();
    fs::write(
        f.config(),
        config.replace("127.0.0.1:0", gateway.base.strip_prefix("http://").unwrap()),
    )
    .unwrap();

    let home = f.dir.path();
    let shell_path = format!(r#"{}:/tools/a b/100%/"node"/a\b/$literal"#, home.display());
    let stub = home.join("systemctl");
    fs::write(
        &stub,
        r#"#!/bin/sh
echo "$*" >> "$HOME/actions"
case "$2" in
  show)
    echo LoadState=loaded
    echo "ActiveState=${MOCK_ACTIVE:-active}"
    echo SubState=running
    echo "UnitFileState=${MOCK_ENABLED:-enabled}"
    echo "MainPID=$GATEWAY_PID"
    echo "MemoryCurrent=1048576"
    echo "ExecMainStatus=78"
    echo "TimeoutStartUSec=1min 30s"
    ;;
  stop) exit "${MOCK_CONTROL_CODE:-0}" ;;
esac
"#,
    )
    .unwrap();
    fs::set_permissions(stub, fs::Permissions::from_mode(0o700)).unwrap();
    let journal = home.join("journalctl");
    fs::write(
        &journal,
        r#"#!/bin/sh
echo "$*" >> "$HOME/journal-actions"
echo '{"__REALTIME_TIMESTAMP":"1234567890000000","PRIORITY":"3","MESSAGE":"Fixture failure"}'
"#,
    )
    .unwrap();
    fs::set_permissions(journal, fs::Permissions::from_mode(0o700)).unwrap();

    let env_dir = home.join(".linebreak");
    fs::create_dir(&env_dir).unwrap();
    fs::write(env_dir.join("env"), "LB_TEST_PASSWORD='unit password'\n").unwrap();
    let command = |prefix| {
        let mut cmd = f.command();
        cmd.arg(prefix)
            .env("PATH", &shell_path)
            .env_remove("LB_TEST_PASSWORD")
            .env_remove("LB_TEST_BEARER")
            .env("GATEWAY_PID", gateway.child.id().to_string());
        cmd
    };
    let run = |args: &[&str], active, enabled, expected| {
        let out = command("service")
            .args(args)
            .env("MOCK_ACTIVE", active)
            .env("MOCK_ENABLED", enabled)
            .output()
            .unwrap();
        let stdout = String::from_utf8(out.stdout).unwrap();
        assert_eq!(out.status.code(), Some(expected), "{stdout}");
        assert!(out.stderr.is_empty());
        stdout
    };

    run(&["install"], "active", "enabled", 0);
    let unit_path = home.join(".config/systemd/user/linebreak.service");
    let unit = fs::read_to_string(&unit_path).unwrap();
    let environment = format!(
        r#"Environment="PATH={}:/{suffix}""#,
        home.display(),
        suffix = r#"tools/a b/100%%/\"node\"/a\\b/$literal"#
    );
    assert!(unit.lines().any(|line| line == environment));
    assert!(
        unit.lines()
            .any(|line| line == "EnvironmentFile=-%h/.linebreak/env")
    );
    assert!(!unit.contains("unit password") && !unit.contains("LB_TEST_BEARER"));
    assert!(unit.contains(&format!(
        "ExecStart=\"{BIN}\" serve --config \"{}\"",
        f.config().display()
    )));

    for action in ["start", "restart"] {
        let output = run(&[action, "--json"], "active", "enabled", 0);
        let data: Value = serde_json::from_str(&output).unwrap();
        assert!(data["readyMs"].is_number());
    }
    run(&["reload"], "active", "enabled", 0);
    run(&["stop"], "inactive", "enabled", 0);
    run(&["enable"], "inactive", "enabled", 0);
    run(&["disable"], "inactive", "disabled", 0);
    run(&["uninstall"], "inactive", "disabled", 0);
    assert!(!unit_path.exists());

    let active = run(&["status", "--json"], "active", "enabled", 0);
    let active: Value = serde_json::from_str(&active).unwrap();
    assert_eq!(active["info"]["pid"], gateway.child.id());
    assert_eq!(active["harnesses"][0]["id"], "mock");
    assert!(run(&["status"], "inactive", "disabled", 3).contains("Inactive"));
    let failed = run(&["status"], "failed", "enabled", 1);
    assert!(failed.contains("Failed (exit 78)"));
    assert!(failed.contains("Recent Error") && failed.contains("Fixture failure"));
    let log = run(
        &["logs", "-n", "30", "-f", "--json"],
        "active",
        "enabled",
        0,
    );
    assert_eq!(
        serde_json::from_str::<Value>(&log).unwrap()["level"],
        "ERROR"
    );
    let status = command("status").arg("--json").output().unwrap();
    assert!(status.status.success());
    assert_eq!(
        serde_json::from_slice::<Value>(&status.stdout).unwrap()["status"],
        "running"
    );
    let harnesses = command("harnesses").arg("--json").output().unwrap();
    assert!(harnesses.status.success());
    assert_eq!(
        serde_json::from_slice::<Value>(&harnesses.stdout).unwrap()["data"][0]["id"],
        "mock"
    );

    let failure = command("service")
        .args(["stop", "--json"])
        .env("MOCK_CONTROL_CODE", "5")
        .output()
        .unwrap();
    assert_eq!(failure.status.code(), Some(5));
    assert_eq!(
        serde_json::from_slice::<Value>(&failure.stdout).unwrap()["ok"],
        false
    );
    let state_mismatch = run(&["stop", "--json"], "active", "enabled", 1);
    assert_eq!(
        serde_json::from_str::<Value>(&state_mismatch).unwrap()["ok"],
        false
    );

    let actions = fs::read_to_string(home.join("actions")).unwrap();
    assert!(actions.lines().all(|args| args.starts_with("--user ")));
    assert!(
        actions
            .lines()
            .any(|args| args.starts_with("--user show linebreak.service "))
    );
    assert!(!actions.contains("--user status"));
    let journal_actions = fs::read_to_string(home.join("journal-actions")).unwrap();
    assert!(journal_actions.contains("--lines=5 --priority=err"));
    assert!(journal_actions.contains("--lines=30 --follow"));
}

#[tokio::test]
async fn serve_logs_cached_update_notice_on_startup() {
    let f = Fixture::new();
    f.write(AUTH, MOCK, "http://127.0.0.1");
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_secs();
    fs::write(
        f.dir.path().join("update-check.json"),
        json!({"checked_at": now, "latest": "99.0.0"}).to_string(),
    )
    .unwrap();

    let mut cmd = f.command();
    cmd.env_remove("LINEBREAK_NO_UPDATE_CHECK")
        .arg("--enable-mock")
        .arg("serve")
        .stderr(Stdio::piped());
    let mut child = cmd.spawn().unwrap();
    let mut logs = BufReader::new(child.stderr.take().unwrap());
    let mut seen = String::new();
    let mut saw_listening = false;
    let mut saw_update = false;
    for _ in 0..16 {
        let mut line = String::new();
        if logs.read_line(&mut line).unwrap() == 0 {
            break;
        }
        seen.push_str(&line);
        if line.contains("address=") {
            saw_listening = true;
        }
        if line.contains("Update available:") && line.contains("linebreak update") {
            saw_update = true;
            break;
        }
    }
    let _ = child.kill();
    let _ = child.wait();
    assert!(saw_listening, "missing listening log:\n{seen}");
    assert!(saw_update, "missing update notice log:\n{seen}");
}

#[tokio::test]
async fn update_endpoint_reports_cached_status_and_guards_active_sessions() {
    let f = Fixture::new();
    f.write(AUTH, MOCK, "http://127.0.0.1");
    let now = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_secs();
    fs::write(
        f.dir.path().join("update-check.json"),
        json!({
            "checked_at": now,
            "latest": "99.0.0",
            "notes": "Release highlights"
        })
        .to_string(),
    )
    .unwrap();
    let s = f.start(true);

    status(s.raw(Method::GET, "/api/update"), 401).await;
    let info = json_body(s.get("/api/update")).await;
    assert_eq!(info["current"], env!("CARGO_PKG_VERSION"));
    assert_eq!(info["latest"], "99.0.0");
    assert_eq!(info["updateAvailable"], true);
    assert_eq!(info["canSelfUpdate"], true);
    assert_eq!(info["restartMode"], "exec");
    assert_eq!(info["inProgress"], false);
    assert_eq!(info["activeSessions"], 0);
    assert_eq!(info["notes"], "Release highlights");

    let sid = json_body(
        s.req(Method::POST, "/api/session")
            .json(&json!({"id":"ses_busy","location":{"directory":f.root()}})),
    )
    .await["data"]["id"]
        .as_str()
        .unwrap()
        .to_owned();
    status(
        s.req(Method::POST, &format!("/api/session/{sid}/prompt"))
            .json(&json!({"id":"m1","text":"slow"})),
        204,
    )
    .await;

    let busy = status(
        s.req(Method::POST, "/api/update")
            .json(&json!({"allowActiveSessions": false})),
        409,
    )
    .await
    .json::<Value>()
    .await
    .unwrap();
    assert_eq!(busy["_tag"], "ActiveSessionsRunning");
    assert_eq!(busy["activeSessions"], 1);
}

#[path = "acp/suite.rs"]
mod acp;
