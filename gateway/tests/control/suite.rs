use super::*;
use std::os::unix::fs::PermissionsExt;

const CONTROL: &str = "/api/control";
const CONFIG: &str = "/api/control/config";

fn action(s: &Server, verb: &str) -> RequestBuilder {
    s.req(Method::POST, CONTROL).json(&json!({"action": verb}))
}

#[tokio::test]
async fn paired_device_can_edit_and_reload_config_with_its_existing_credentials() {
    let f = Fixture::new();
    f.write(AUTH, MOCK, "http://desk.test");
    let pairing = f.start(true);
    let paired = json_body(pairing.raw(Method::GET, &format!("/auth/connect/{}", f.pair()))).await;
    drop(pairing);
    f.write("", MOCK, "http://desk.test");
    let paired_request = |server: &Server, method, path| {
        server.raw(method, path).basic_auth(
            paired["username"].as_str().unwrap(),
            paired["token"].as_str(),
        )
    };
    fs::set_permissions(f.config(), fs::Permissions::from_mode(0o640)).unwrap();
    let s = f.start(true);
    assert_eq!(
        json_body(paired_request(&s, Method::GET, CONTROL)).await["managedService"],
        false
    );
    status(
        paired_request(&s, Method::POST, CONTROL).json(&json!({"action": "restart"})),
        501,
    )
    .await;
    status(s.raw(Method::GET, CONFIG), 401).await;
    status(
        s.raw(Method::POST, CONTROL)
            .json(&json!({"action": "stop"})),
        401,
    )
    .await;
    let response = status(paired_request(&s, Method::GET, CONFIG), 200).await;
    assert_eq!(response.headers()["cache-control"], "no-store");
    let initial: Value = response.json().await.unwrap();
    let old_text = initial["text"].as_str().unwrap();
    let rev = &initial["revision"];
    let edit = |text: &str, revision: &Value| {
        paired_request(&s, Method::PUT, CONFIG).json(&json!({"text": text, "revision": revision}))
    };
    let reload = || paired_request(&s, Method::POST, CONTROL).json(&json!({"action": "reload"}));
    status(edit("[server", rev), 422).await;
    assert_eq!(fs::read_to_string(f.config()).unwrap(), old_text);

    let draft = old_text.replace("desk.test", "changed.test");
    let saved = json_body(edit(&draft, rev)).await;
    assert_eq!(saved["text"], draft);
    assert_ne!(saved["revision"], *rev);
    assert_eq!(
        fs::metadata(f.config()).unwrap().permissions().mode() & 0o777,
        0o640
    );
    status(edit(old_text, rev), 409).await;
    assert_eq!(
        json_body(paired_request(&s, Method::GET, "/api/info")).await["urls"][0],
        "http://desk.test"
    );
    status(reload(), 200).await;
    assert_eq!(
        json_body(paired_request(&s, Method::GET, "/api/info")).await["urls"][0],
        "http://changed.test"
    );

    let needs_restart = draft.replace("127.0.0.1:0", "127.0.0.1:4096");
    let saved = json_body(edit(&needs_restart, &saved["revision"])).await;
    assert_eq!(saved["restartRequired"], true);
    status(reload(), 412).await;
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
        let mut s = f.start(true);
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
    let s = f.start(true);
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
