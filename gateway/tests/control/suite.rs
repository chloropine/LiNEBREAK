use super::*;
use std::os::unix::fs::PermissionsExt;

const CONTROL: &str = "/api/control";
const CONFIG: &str = "/api/control/config";

fn enabled(fixture: &Fixture) -> Command {
    let mut command = fixture.command();
    command.env("LINEBREAK_REMOTE_CONTROL", "1");
    command
}

fn config_edit(s: &Server, text: &str, rev: &Value) -> RequestBuilder {
    s.req(Method::PUT, CONFIG)
        .json(&json!({"text": text, "revision": rev}))
}

fn action(s: &Server, verb: &str) -> RequestBuilder {
    s.req(Method::POST, CONTROL).json(&json!({"action": verb}))
}

#[tokio::test]
async fn remote_config_requires_operator_access_and_checks_revision() {
    let f = Fixture::new();
    f.write(AUTH, MOCK, "http://desk.test");
    let disabled = f.start(true);
    status(disabled.get(CONFIG), 404).await;
    drop(disabled);

    fs::set_permissions(f.config(), fs::Permissions::from_mode(0o640)).unwrap();
    let s = f.start_command(enabled(&f), true);
    assert_eq!(json_body(s.get(CONTROL)).await["managedService"], false);
    status(action(&s, "restart"), 501).await;
    status(s.raw(Method::GET, CONFIG), 401).await;
    let paired = json_body(s.raw(Method::GET, &format!("/auth/connect/{}", f.pair()))).await;
    status(
        s.raw(Method::GET, CONFIG).basic_auth(
            paired["username"].as_str().unwrap(),
            paired["token"].as_str(),
        ),
        403,
    )
    .await;

    let response = status(
        s.raw(Method::GET, CONFIG)
            .basic_auth("mobile", Some("unit password")),
        200,
    )
    .await;
    assert_eq!(response.headers()["cache-control"], "no-store");
    let initial: Value = response.json().await.unwrap();
    let old_text = initial["text"].as_str().unwrap();
    let rev = &initial["revision"];
    status(config_edit(&s, "[server", rev), 422).await;
    assert_eq!(fs::read_to_string(f.config()).unwrap(), old_text);

    let draft = old_text.replace("desk.test", "changed.test");
    let saved = json_body(config_edit(&s, &draft, rev)).await;
    assert_eq!(saved["text"], draft);
    assert_ne!(saved["revision"], *rev);
    assert_eq!(
        fs::metadata(f.config()).unwrap().permissions().mode() & 0o777,
        0o640
    );
    status(config_edit(&s, old_text, rev), 409).await;
    assert_eq!(
        json_body(s.get("/api/info")).await["urls"][0],
        "http://desk.test"
    );
    status(action(&s, "reload"), 200).await;
    assert_eq!(
        json_body(s.get("/api/info")).await["urls"][0],
        "http://changed.test"
    );

    let needs_restart = draft.replace("127.0.0.1:0", "127.0.0.1:4096");
    let saved = json_body(config_edit(&s, &needs_restart, &saved["revision"])).await;
    assert_eq!(saved["restartRequired"], true);
    status(action(&s, "reload"), 412).await;
    assert_eq!(fs::read_to_string(f.config()).unwrap(), needs_restart);
}

#[tokio::test]
async fn remote_service_actions_acknowledge_before_exit_and_reject_active_sessions() {
    for verb in ["restart", "stop"] {
        let f = Fixture::new();
        f.write(AUTH, MOCK, "http://desk.test");
        let stub = f.dir.path().join("systemctl");
        fs::write(
            &stub,
            r#"#!/bin/sh
case "$2" in
  show) printf 'LoadState=loaded\nActiveState=active\nMainPID=%s\n' "$PPID" ;;
  restart|stop)
    printf '%s\n' "$*" > "$HOME/action"
    kill -TERM "$PPID"
    ;;
  *) exit 1 ;;
esac
"#,
        )
        .unwrap();
        fs::set_permissions(stub, fs::Permissions::from_mode(0o700)).unwrap();
        let mut s = f.start_command(enabled(&f), true);
        assert_eq!(json_body(s.get(CONTROL)).await["managedService"], true);
        json_body(s.create("ses_one", &f.root())).await;
        let db = f.db();
        db.execute("UPDATE sessions SET active='test'", []).unwrap();
        status(action(&s, verb), 409).await;
        status(action(&s, "reload"), 409).await;
        assert!(!f.dir.path().join("action").exists());
        db.execute("UPDATE sessions SET active=NULL", []).unwrap();
        let pid = s.child.id();
        assert_eq!(json_body(action(&s, verb)).await["pid"], pid);
        assert_eq!(
            fs::read_to_string(f.dir.path().join("action"))
                .unwrap()
                .trim(),
            format!("--user {verb} --no-block linebreak.service"),
        );
        assert!(s.child.wait().unwrap().success());
    }
}

#[tokio::test]
async fn remote_service_canceled_job_releases_the_admission_gate() {
    let f = Fixture::new();
    f.write(AUTH, MOCK, "http://desk.test");
    let stub = f.dir.path().join("systemctl");
    fs::write(
        &stub,
        r#"#!/bin/sh
case "$*" in
  *--property=Job*) printf '\n' ;;
  *show*) printf 'LoadState=loaded\nActiveState=active\nMainPID=%s\n' "$PPID" ;;
  *restart*) exit 0 ;;
  *) exit 1 ;;
esac
"#,
    )
    .unwrap();
    fs::set_permissions(stub, fs::Permissions::from_mode(0o700)).unwrap();
    let s = f.start_command(enabled(&f), true);
    json_body(s.create("ses_one", &f.root())).await;
    status(action(&s, "restart"), 200).await;
    timeout(WATCHDOG, async {
        loop {
            match s.prompt().send().await.unwrap().status().as_u16() {
                204 => break,
                409 => continue,
                other => panic!("unexpected admission status {other}"),
            }
        }
    })
    .await
    .unwrap();
}
