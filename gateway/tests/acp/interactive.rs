use super::*;
use base64::engine::general_purpose::STANDARD;
async fn until(feed: &mut Feed, kind: &str) -> Value {
    timeout(WATCHDOG, async {
        loop {
            let line = feed.frame().await;
            if let Some(raw) = line.strip_prefix("data: ") {
                let v: Value = serde_json::from_str(raw).unwrap();
                if v["type"] == kind {
                    return v["data"].clone();
                }
            }
        }
    })
    .await
    .unwrap_or_else(|_| panic!("missing {kind}"))
}
async fn ask(s: &Server, feed: &mut Feed, sid: &str, mid: &str, text: &str) -> Value {
    status(prompt(s, sid, mid, text), 204).await;
    let permission = text == "permission";
    let event = until(
        feed,
        if permission {
            "permission.asked"
        } else {
            "form.created"
        },
    )
    .await;
    let list = json_body(api(
        s,
        Method::GET,
        if permission {
            "/api/permission/request"
        } else {
            "/api/form"
        },
    ))
    .await;
    let row = list["data"][0].clone();
    assert_eq!(row["id"], event["id"]);
    assert_eq!(event["harnessID"], "codex");
    row
}
#[tokio::test]
async fn settlement_and_generation_loss() {
    let f = Fixture::new();
    configured(&f, "normal");
    let s = f.start(true);
    let sid = create(&s, &f).await;
    let mut feed = Feed::connect(&s).await;
    let r = ask(&s, &mut feed, &sid, "choice", "permission").await;
    assert_eq!(r["action"], "edit");
    assert_eq!(r["source"]["id"], "call-native");
    assert_eq!(r["save"], json!(["save"]));
    assert!(
        r["metadata"]["files"][0]["patch"]
            .as_str()
            .unwrap()
            .contains("+new")
    );
    assert_eq!(
        json_body(s.get("/api/permission/request")).await["data"],
        json!([])
    );
    let url = format!(
        "/api/session/{sid}/permission/{}/reply",
        r["id"].as_str().unwrap()
    );
    status(
        s.req(Method::POST, &url)
            .json(&json!({"decision":"once","optionID":"a"})),
        404,
    )
    .await;
    status(
        api(&s, Method::POST, &url).json(&json!({"decision":"once"})),
        422,
    )
    .await;
    let reply = || {
        api(&s, Method::POST, &url)
            .json(&json!({"decision":"once","optionID":"a"}))
            .send()
    };
    let (a, b) = tokio::join!(reply(), reply());
    let mut codes = [a.unwrap().status().as_u16(), b.unwrap().status().as_u16()];
    codes.sort();
    assert_eq!(codes, [204, 409]);
    until(&mut feed, "session.execution.succeeded").await;
    let responses = fs::read_to_string(Path::new(&f.root()).join("answers.jsonl")).unwrap();
    let lines = responses.lines().collect::<Vec<_>>();
    assert_eq!(lines.len(), 1);
    assert_eq!(
        serde_json::from_str::<Value>(lines[0]).unwrap()["result"],
        json!({"outcome":{"outcome":"selected","optionId":"a"}})
    );
    for flow in ["form", "global", "url"] {
        let r = ask(&s, &mut feed, &sid, flow, flow).await;
        let owner = r["sessionID"].as_str().unwrap();
        assert_eq!(owner, if flow == "global" { "global" } else { &sid });
        let path = format!("/api/session/{owner}/form/{}", r["id"].as_str().unwrap());
        let url = format!("{path}/reply");
        if flow == "global" {
            status(
                api(&s, Method::GET, &path)
                    .query(&[("location[directory]", format!("{}/sub", f.root()))]),
                404,
            )
            .await;
        }
        let answer = if flow == "url" {
            json!({"consent":true})
        } else {
            json!({"label":"ok","how":"b","paths":["a"]})
        };
        status(
            api(&s, Method::POST, &url).json(&json!({"answer":{"label":"x"}})),
            422,
        )
        .await;
        status(
            api(&s, Method::POST, &url).json(&json!({"answer":answer})),
            204,
        )
        .await;
        assert_eq!(
            json_body(api(&s, Method::GET, &path)).await["data"]["state"],
            json!({"status":"answered","answer":answer})
        );
        until(&mut feed, "session.execution.succeeded").await;
        let lines = fs::read_to_string(Path::new(&f.root()).join("answers.jsonl")).unwrap();
        let reply: Value = serde_json::from_str(lines.lines().last().unwrap()).unwrap();
        assert_eq!(
            reply["result"],
            if flow == "url" {
                json!({"action":"accept"})
            } else {
                json!({"action":"accept","content":answer})
            }
        );
    }
    let r = ask(&s, &mut feed, &sid, "denied", "permission").await;
    let url = format!(
        "/api/session/{sid}/permission/{}/reply",
        r["id"].as_str().unwrap()
    );
    status(
        api(&s, Method::POST, &url)
            .json(&json!({"decision":"reject","message":"No permanent choice"})),
        204,
    )
    .await;
    assert_eq!(
        until(&mut feed, "session.execution.interrupted").await["reason"],
        "superseded"
    );
    until(&mut feed, "session.inbox.delivered").await;
    until(&mut feed, "session.execution.succeeded").await;
    assert!(
        messages(&s, &sid)
            .await
            .iter()
            .any(|m| m["type"] == "user" && m["text"] == "No permanent choice")
    );
    let r = ask(&s, &mut feed, &sid, "dismiss", "form").await;
    let path = format!("/api/session/{sid}/form/{}", r["id"].as_str().unwrap());
    status(
        api(&s, Method::DELETE, &path).query(&[("message", "Later")]),
        204,
    )
    .await;
    assert_eq!(
        json_body(api(&s, Method::GET, &path)).await["data"]["state"],
        json!({"status":"cancelled","message":"Later"})
    );
    json_body(api(
        &s,
        Method::POST,
        &format!("/api/session/{sid}/interrupt"),
    ))
    .await;
    until(&mut feed, "session.execution.interrupted").await;
    let r = ask(&s, &mut feed, &sid, "cancel", "global").await;
    let path = format!("/api/session/global/form/{}", r["id"].as_str().unwrap());
    json_body(api(
        &s,
        Method::POST,
        &format!("/api/session/{sid}/interrupt?resume=true"),
    ))
    .await;
    until(&mut feed, "session.execution.interrupted").await;
    assert_eq!(
        json_body(api(&s, Method::GET, &path)).await["data"]["state"]["status"],
        "cancelled"
    );
    status(api(&s, Method::DELETE, &path), 409).await;
    status(prompt(&s, &sid, "crash-approval", "crash-approval"), 204).await;
    until(&mut feed, "permission.asked").await;
    until(&mut feed, "session.execution.failed").await;
    assert_eq!(
        json_body(api(&s, Method::GET, "/api/permission/request")).await["data"],
        json!([])
    );
}
#[tokio::test]
async fn durable_order_and_supersession() {
    let f = Fixture::new();
    configured(&f, "normal");
    let s = f.start(false);
    let sid = create(&s, &f).await;
    let mut feed = Feed::connect(&s).await;
    status(prompt(&s, &sid, "waiting", "wait"), 204).await;
    until(&mut feed, "session.text.delta").await;
    let base = format!("/api/session/{sid}");
    for mid in ["first", "next", "discard"] {
        status(
            api(&s, Method::POST, &format!("{base}/prompt"))
                .json(&json!({"id":mid,"text":format!("short-{mid}"),"delivery":"queue"})),
            204,
        )
        .await;
        assert_eq!(
            until(&mut feed, "session.inbox.enqueued").await["inboxID"],
            mid
        );
    }
    assert_eq!(
        json_body(api(&s, Method::GET, &format!("{base}/inbox"))).await["data"]
            .as_array()
            .unwrap()
            .len(),
        3
    );
    for _ in 0..2 {
        status(
            api(&s, Method::DELETE, &format!("{base}/inbox/discard")),
            204,
        )
        .await;
    }
    until(&mut feed, "session.inbox.cancelled").await;
    status(
        api(&s, Method::PATCH, &format!("{base}/inbox/next")).json(&json!({"delivery":"steer"})),
        204,
    )
    .await;
    until(&mut feed, "session.inbox.delivery.changed").await;
    assert_eq!(
        until(&mut feed, "session.execution.interrupted").await["reason"],
        "superseded"
    );
    for mid in ["next", "first"] {
        assert_eq!(
            until(&mut feed, "session.inbox.delivered").await["inboxID"],
            mid
        );
        until(&mut feed, "session.execution.succeeded").await;
    }
    assert_eq!(
        json_body(api(&s, Method::GET, &format!("{base}/inbox"))).await["data"],
        json!([])
    );
    let users = messages(&s, &sid)
        .await
        .into_iter()
        .filter(|v| v["type"] == "user")
        .map(|v| v["id"].as_str().unwrap().to_owned())
        .collect::<Vec<_>>();
    assert_eq!(users, ["first", "next", "waiting"]);
}
#[tokio::test]
async fn temporary_artifacts_can_be_read_outside_the_workspace() {
    let f = Fixture::new();
    configured(&f, "normal");
    let tmp = tempfile::tempdir_in("/tmp").unwrap();
    let folder = tmp.path().to_str().unwrap();
    let uploads = tmp.path().join("private/uploads");
    let data = tmp.path().join("data");
    fs::create_dir_all(&uploads).unwrap();
    fs::write(uploads.join("private.txt"), "upload").unwrap();
    let config = fs::read_to_string(f.config())
        .unwrap()
        .replace("data_dir='db'", &format!("data_dir={data:?}"))
        .replace("[server]", &format!("[server]\nupload_dir={uploads:?}"));
    fs::write(f.config(), config).unwrap();
    let png = BASE64
        .decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a0u8AAAAASUVORK5CYII=")
        .unwrap();
    fs::write(tmp.path().join("preview image.png"), &png).unwrap();
    let report = tmp.path().join("report.txt");
    fs::write(&report, "temporary report").unwrap();
    std::os::unix::fs::symlink(&report, tmp.path().join("alias.txt")).unwrap();
    let original = tmp.path().join("original.txt");
    fs::write(&original, "linked file").unwrap();
    fs::hard_link(original, tmp.path().join("linked.txt")).unwrap();
    let s = f.start(false);

    let preview = status(
        api(&s, Method::GET, "/api/fs/read/preview%20image.png")
            .query(&[("location[directory]", folder)]),
        200,
    )
    .await;
    assert_eq!(preview.headers()["content-type"], "image/png");
    assert_eq!(preview.bytes().await.unwrap().as_ref(), png);
    let read = |file: &str| {
        api(&s, Method::GET, &format!("/api/fs/read/{file}"))
            .query(&[("location[directory]", folder)])
    };
    let response = status(read("report.txt").header("Range", "bytes=0-8"), 206).await;
    assert_eq!(response.text().await.unwrap(), "temporary");
    status(read("missing.txt"), 404).await;
    status(read("alias.txt"), 403).await;
    status(read("linked.txt"), 403).await;
    status(read("private/uploads/private.txt"), 403).await;
    status(read("data/linebreak.sqlite3"), 403).await;
    status(
        s.raw(Method::GET, "/api/fs/read/report.txt")
            .query(&[("location[directory]", folder)]),
        401,
    )
    .await;
    status(
        api(&s, Method::GET, "/api/fs/list").query(&[("path", folder)]),
        403,
    )
    .await;
    status(
        api(&s, Method::POST, "/api/experimental/fs/write")
            .query(&[("path", &report)])
            .header("Content-Type", "application/octet-stream")
            .body("replacement"),
        403,
    )
    .await;
    assert_eq!(fs::read_to_string(report).unwrap(), "temporary report");
}

#[tokio::test]
async fn files_validators_media_and_uploads() {
    let f = Fixture::new();
    configured(&f, "normal");
    let uploads = f.dir.path().join("private/uploads");
    let config = fs::read_to_string(f.config())
        .unwrap()
        .replace("[server]", &format!("[server]\nupload_dir={uploads:?}"));
    let other = f.dir.path().join("other");
    fs::create_dir(&other).unwrap();
    fs::write(
        f.config(),
        format!("{config}\n[harnesses.mock]\nworkspace_roots=[{other:?}]"),
    )
    .unwrap();
    fs::write(Path::new(&f.root()).join("sub/file.txt"), b"abcdef").unwrap();
    std::os::unix::fs::symlink(&other, Path::new(&f.root()).join("escape")).unwrap();
    fs::write(other.join("other.txt"), "foreign").unwrap();
    let s = f.start(true);
    let path = "/api/fs/read/sub/file.txt";
    let res = status(api(&s, Method::GET, path).header("Range", "bytes=0-1"), 206).await;
    let etag = res.headers()["etag"].clone();
    let modified = res.headers()["last-modified"].clone();
    assert_eq!(res.headers()["content-range"], "bytes 0-1/6");
    assert_eq!(res.text().await.unwrap(), "ab");
    status(
        api(&s, Method::GET, path).header("If-None-Match", etag),
        304,
    )
    .await;
    status(
        api(&s, Method::GET, path).header("If-Modified-Since", modified),
        304,
    )
    .await;
    assert_eq!(
        status(api(&s, Method::GET, path).header("Range", "bytes=6-"), 416)
            .await
            .headers()["content-range"],
        "bytes */6"
    );
    status(api(&s, Method::GET, "/api/fs/read/escape/other.txt"), 403).await;
    assert_eq!(
        json_body(api(
            &s,
            Method::GET,
            "/api/fs/find?query=.txt&type=file&limit=1"
        ))
        .await["data"],
        json!(["sub/file.txt"])
    );
    assert_eq!(
        json_body(api(&s, Method::GET, "/api/fs/list?path=sub")).await["data"],
        json!([{"path":"file.txt","type":"file"}])
    );
    status(s.get(path).query(&[("location[directory]", f.root())]), 404).await;
    let target = "/tmp/linebreak/uploads/2509241b-7ec7-4bb5-b83b-a9693aabe7a4/test.txt";
    let write = "/api/experimental/fs/write";
    for text in ["initial", "replacement"] {
        assert_eq!(
            json_body(
                api(&s, Method::POST, write)
                    .query(&[("path", target)])
                    .header("Content-Type", "application/octet-stream")
                    .body(text)
            )
            .await["data"]["path"],
            target
        );
    }
    assert_eq!(
        fs::read_to_string(uploads.join(target.strip_prefix("/tmp/linebreak/uploads/").unwrap()))
            .unwrap(),
        "replacement"
    );
    let uploaded = api(&s, Method::GET, "/api/fs/read/test.txt")
        .query(&[("location[directory]", target.rsplit_once('/').unwrap().0)]);
    assert_eq!(
        status(uploaded, 200).await.text().await.unwrap(),
        "replacement"
    );
    status(
        s.get("/api/fs/read/test.txt")
            .query(&[("location[directory]", target.rsplit_once('/').unwrap().0)]),
        403,
    )
    .await;
    status(
        s.req(Method::POST, write)
            .query(&[("path", target)])
            .header("Content-Type", "application/octet-stream")
            .body("foreign"),
        403,
    )
    .await;
    status(
        api(&s, Method::POST, write)
            .query(&[("path", format!("{}/escape/other.txt", f.root()))])
            .header("Content-Type", "application/octet-stream")
            .body("foreign"),
        403,
    )
    .await;
    let sid = create(&s, &f).await;
    let mut feed = Feed::connect(&s).await;
    status(prompt(&s, &sid, "image", "media"), 204).await;
    until(&mut feed, "session.execution.succeeded").await;
    let media =
        "/api/experimental/media/ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
    assert_eq!(
        status(api(&s, Method::GET, media), 200)
            .await
            .bytes()
            .await
            .unwrap()
            .as_ref(),
        b"abc"
    );
    status(s.get(media), 404).await;
}

const DEVICE: &str = "4153df3b-3634-45f1-b7fa-3ff5a9c31a00";
type Lines = tokio::io::Lines<tokio::io::BufReader<tokio::process::ChildStdout>>;
async fn decrypt(lines: &mut Lines, key: &[u8; 32]) -> Value {
    use aes_gcm::{
        Aes256Gcm, KeyInit,
        aead::{Aead, Payload},
    };
    let raw = timeout(WATCHDOG, lines.next_line())
        .await
        .expect("relay delivery")
        .unwrap()
        .unwrap();
    let env: Value = serde_json::from_str(&raw).unwrap();
    assert_eq!(env.as_object().unwrap().len(), 3);
    assert_eq!(env["v"], 2);
    assert_eq!(env["ref"], DEVICE);
    let sealed = STANDARD.decode(env["box"].as_str().unwrap()).unwrap();
    assert!(sealed.len() <= 2700);
    let (nonce, cipher) = sealed
        .split_first_chunk::<12>()
        .expect("relay envelope nonce");
    let plain = Aes256Gcm::new(key.into())
        .decrypt(
            nonce.into(),
            Payload {
                msg: cipher,
                aad: format!("LiNEBREAK mobile notifications v2:{DEVICE}").as_bytes(),
            },
        )
        .unwrap();
    let body: Value = serde_json::from_slice(&plain).unwrap();
    assert_eq!(body["v"], 1);
    assert!(body["time"].is_i64());
    body
}
#[tokio::test]
async fn relay_encryption_mutes_and_principal_isolation() {
    use p256::{
        PublicKey, SecretKey,
        ecdh::diffie_hellman,
        elliptic_curve::{Generate, sec1::ToSec1Point},
    };
    use tokio::io::AsyncBufReadExt;
    let f = Fixture::new();
    configured(&f, "normal");
    let mut relay = tokio::process::Command::new("/usr/bin/python3")
        .arg(Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/acp/relay.py"))
        .current_dir(f.dir.path())
        .kill_on_drop(true)
        .stdout(Stdio::piped())
        .spawn()
        .unwrap();
    let mut lines = tokio::io::BufReader::new(relay.stdout.take().unwrap()).lines();
    let origin = lines.next_line().await.unwrap().unwrap();
    let cfg = fs::read_to_string(f.config()).unwrap();
    let second = cfg
        .split_once("[harnesses.codex]")
        .unwrap()
        .1
        .split_once("[harnesses.absent]")
        .unwrap()
        .0;
    fs::write(
        f.config(),
        format!("{cfg}\n[harnesses.claude]{second}\n[push]\nrelay_origin={origin:?}"),
    )
    .unwrap();
    let s = f.start(true);
    let registry = "/api/experimental/push";
    let device = format!("{registry}/device/{DEVICE}");
    let phone = SecretKey::generate();
    let expires = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_millis() as u64
        + IDLE.as_millis() as u64;
    let registration = json!({"name":"Phone","platform":"android","publicKey":STANDARD.encode(phone.public_key().to_sec1_point(false).as_bytes()),"expiresAt":expires,"callbackURL":format!("{origin}/v2/notify/test-token"),"settings":{"default":"all"}});
    for (field, val) in [
        (
            "callbackURL",
            json!("http://127.0.0.1/v2/notify/test-token"),
        ),
        (
            "callbackURL",
            json!(format!("{origin}/v2/notify/test-token?")),
        ),
        ("publicKey", json!(STANDARD.encode([4u8; 65]))),
        ("expiresAt", json!(0)),
    ] {
        let mut bad = registration.clone();
        bad[field] = val;
        status(s.req(Method::PUT, &device).json(&bad), 400).await;
    }
    let registered = json_body(s.req(Method::PUT, &device).json(&registration)).await;
    assert_eq!(
        registered,
        json_body(s.req(Method::PUT, &device).json(&registration)).await
    );
    assert_eq!(
        json_body(
            s.raw(Method::GET, registry)
                .basic_auth("mobile", Some("unit password"))
        )
        .await["data"]["devices"],
        json!([])
    );
    let pk = PublicKey::from_sec1_bytes(
        &STANDARD
            .decode(registered["data"]["publicKey"].as_str().unwrap())
            .unwrap(),
    )
    .unwrap();
    let shared = diffie_hellman(phone.to_nonzero_scalar(), pk.as_affine());
    let mut key = [0; 32];
    hkdf::Hkdf::<sha2::Sha256>::new(Some(DEVICE.as_bytes()), shared.raw_secret_bytes())
        .expand(b"LiNEBREAK mobile notifications v2", &mut key)
        .unwrap();
    for h in ["codex", "claude"] {
        let req = |m, path: &str| {
            s.raw(m, path)
                .bearer_auth("bear")
                .header("X-LiNEBREAK-Harness", h)
        };
        let sid = format!("ses_{h}");
        json_body(
            req(Method::POST, "/api/session")
                .json(&json!({"id":sid,"location":{"directory":f.root()}})),
        )
        .await;
        let base = format!("/api/session/{sid}");
        let mut feed = Feed::connect(&s).await;
        for kind in ["permission", "form"] {
            status(
                req(Method::POST, &format!("{base}/prompt")).json(&json!({"id":kind,"text":kind})),
                204,
            )
            .await;
            let attention = decrypt(&mut lines, &key).await;
            assert_eq!(attention["type"], kind);
            assert_eq!(attention["sessionID"], sid);
            assert_eq!(attention["harnessID"], h);
            assert_eq!(attention["directory"], f.root());
            let rid = attention["id"].as_str().unwrap();
            let reply = if kind == "permission" {
                json!({"decision":"always"})
            } else {
                json!({"answer":{"label":"ok"}})
            };
            status(
                req(Method::POST, &format!("{base}/{kind}/{rid}/reply")).json(&reply),
                204,
            )
            .await;
            let clear = decrypt(&mut lines, &key).await;
            assert_eq!(clear["type"], "clear");
            assert_eq!(clear["ids"], json!([rid]));
            let turn = decrypt(&mut lines, &key).await;
            assert_eq!(turn["data"]["outcome"], "succeeded");
            assert_eq!(turn["harnessID"], h);
            until(&mut feed, "session.execution.succeeded").await;
            status(
                req(Method::POST, &format!("{base}/view")).json(&json!({"idle":turn["time"]})),
                204,
            )
            .await;
            assert_eq!(decrypt(&mut lines, &key).await["ids"], json!([turn["id"]]));
        }
        let mute = format!("{device}/session/{sid}");
        status(req(Method::PUT, &mute).json(&json!({"level":"none"})), 204).await;
        assert_eq!(
            json_body(s.get(registry)).await["data"]["devices"][0]["sessions"][&sid]["level"],
            "none"
        );
        status(
            req(Method::POST, &format!("{base}/prompt"))
                .json(&json!({"id":"quiet","text":"short-muted"})),
            204,
        )
        .await;
        until(&mut feed, "session.execution.succeeded").await;
        assert_eq!(f.db().query_row("SELECT COUNT(*) FROM alerts WHERE sid=? AND json_extract(payload,'$.type')='turn'",[&sid],|r|r.get::<_,i64>(0)).unwrap(),0);
        status(req(Method::DELETE, &mute), 204).await;
    }
    let relay_status = f.dir.path().join("status");
    fs::write(&relay_status, "429").unwrap();
    status(prompt(&s, "ses_codex", "retry", "refusal"), 204).await;
    let first = decrypt(&mut lines, &key).await;
    assert_eq!(first["data"]["outcome"], "failed");
    fs::write(&relay_status, "503").unwrap();
    assert_eq!(decrypt(&mut lines, &key).await, first);
    fs::write(&relay_status, "200").unwrap();
    assert_eq!(decrypt(&mut lines, &key).await, first);
    fs::write(&relay_status, "410").unwrap();
    status(
        api(&s, Method::POST, "/api/session/ses_codex/view").json(&json!({"idle":first["time"]})),
        204,
    )
    .await;
    assert_eq!(decrypt(&mut lines, &key).await["ids"], json!([first["id"]]));
    timeout(WATCHDOG, async {
        loop {
            if json_body(s.get(registry)).await["data"]["devices"] == json!([]) {
                break;
            }
        }
    })
    .await
    .unwrap();
    for _ in 0..2 {
        status(s.req(Method::DELETE, &device), 204).await;
    }
}

#[tokio::test]
async fn negotiated_steering_and_restart_with_pending_queue() {
    let f = Fixture::new();
    configured(&f, "steer");
    let s = f.start(false);
    let sid = create(&s, &f).await;
    let base = format!("/api/session/{sid}");
    let mut feed = Feed::connect(&s).await;
    status(prompt(&s, &sid, "live", "wait"), 204).await;
    until(&mut feed, "session.text.delta").await;
    let send = |mid: &str, delivery: &str| {
        api(&s, Method::POST, &format!("{base}/prompt"))
            .json(&json!({"id":mid,"text":mid,"delivery":delivery}))
    };
    status(send("short-in-flight", "steer"), 204).await;
    until(&mut feed, "session.inbox.delivered").await;
    let users = messages(&s, &sid)
        .await
        .into_iter()
        .filter(|v| v["type"] == "user")
        .collect::<Vec<_>>();
    assert_eq!(users.len(), 2);
    assert_eq!(users[0]["id"], "short-in-flight");
    assert_eq!(users[1]["text"], "wait");
    status(send("short-restart", "queue"), 204).await;
    assert_eq!(
        json_body(api(&s, Method::GET, &format!("{base}/inbox"))).await["data"][0]["id"],
        "short-restart"
    );
    drop(feed);
    drop(s);
    let s = f.start(false);
    timeout(WATCHDOG, async {
        loop {
            if messages(&s, &sid)
                .await
                .iter()
                .any(|m| m["type"] == "idle" && m["outcome"] == "succeeded")
            {
                break;
            }
            tokio::task::yield_now().await;
        }
    })
    .await
    .unwrap();
    let log = fs::read_to_string(Path::new(&f.root()).join("rpc.jsonl")).unwrap();
    let methods = log
        .lines()
        .map(|line| serde_json::from_str::<Value>(line).unwrap())
        .collect::<Vec<_>>();
    assert_eq!(
        methods
            .iter()
            .filter(|m| m["method"] == "session/steer")
            .count(),
        1
    );
    assert!(!methods.iter().any(|m| m["method"] == "session/cancel"));
    assert_eq!(
        methods
            .iter()
            .filter(|m| m["method"] == "session/prompt")
            .count(),
        2
    );
}

#[tokio::test]
async fn opencode_two_questions_fold_free_text_alternatives_and_round_trip() {
    let f = Fixture::new();
    configured(&f, "normal");
    let config = fs::read_to_string(f.config())
        .unwrap()
        .replace("[harnesses.codex]", "[harnesses.opencode]");
    fs::write(f.config(), config).unwrap();
    let s = f.start(false);
    let req = |method, path: &str| {
        s.raw(method, path)
            .bearer_auth("bear")
            .header("X-Linebreak-Harness", "opencode")
    };
    let sid = json_body(
        req(Method::POST, "/api/session")
            .json(&json!({"id":"ses_form","location":{"directory":f.root()}})),
    )
    .await;
    assert_eq!(sid["data"]["id"], "ses_form");
    let mut feed = Feed::connect(&s).await;
    status(
        req(Method::POST, "/api/session/ses_form/prompt")
            .json(&json!({"id":"m","text":"two-questions"})),
        204,
    )
    .await;
    let asked = until(&mut feed, "form.created").await;
    let listed = json_body(req(Method::GET, "/api/form")).await;
    let form = &listed["data"][0];
    assert_eq!(asked["id"], form["id"]);
    let fields = form["fields"].as_array().unwrap();
    assert_eq!(fields.len(), 2);
    assert_eq!(fields[0]["key"], "q0");
    assert_eq!(fields[0]["custom"], true);
    assert_eq!(fields[0]["options"][0]["description"], "Build locally");
    assert_eq!(fields[1]["key"], "q1");
    assert_eq!(fields[1]["options"][0]["label"], "Testing");
    let url = format!(
        "/api/session/ses_form/form/{}/reply",
        form["id"].as_str().unwrap()
    );
    status(
        req(Method::POST, &url).json(&json!({"answer":{"q0":"x","q1":"test"}})),
        422,
    )
    .await;
    status(
        req(Method::POST, &url).json(&json!({"answer":{"q0":"Deploy","q1":"test"}})),
        204,
    )
    .await;
    until(&mut feed, "session.execution.succeeded").await;
    let native = fs::read_to_string(Path::new(&f.root()).join("answers.jsonl")).unwrap();
    assert_eq!(
        serde_json::from_str::<Value>(native.lines().last().unwrap()).unwrap()["result"],
        json!({"action":"accept","content":{"q0_custom":"Deploy","q1":"test"}})
    );
}

#[tokio::test]
async fn permission_rejection_followup_steers_and_skips_blank_reasons() {
    // 1. Non-steering harness: blank message sends no follow-up; non-empty message supersedes
    //    the live turn after reject_once and dispatches as the next prompt.
    let f = Fixture::new();
    configured(&f, "normal");
    let s = f.start(false);
    let sid = create(&s, &f).await;
    let mut feed = Feed::connect(&s).await;

    status(
        prompt(&s, &sid, "blank-reject", "permission-reject-once"),
        204,
    )
    .await;
    let perm_blank = until(&mut feed, "permission.asked").await["id"]
        .as_str()
        .unwrap()
        .to_owned();
    status(
        api(
            &s,
            Method::POST,
            &format!("/api/session/{sid}/permission/{perm_blank}/reply"),
        )
        .json(&json!({"decision":"reject","message":"   "})),
        204,
    )
    .await;
    until(&mut feed, "session.execution.succeeded").await;
    assert_eq!(
        json_body(api(&s, Method::GET, &format!("/api/session/{sid}/inbox"))).await["data"],
        json!([])
    );
    let users_after_blank = messages(&s, &sid)
        .await
        .into_iter()
        .filter(|m| m["type"] == "user")
        .map(|m| m["text"].as_str().unwrap().to_owned())
        .collect::<Vec<_>>();
    assert_eq!(users_after_blank, ["permission-reject-once"]);

    status(
        prompt(
            &s,
            &sid,
            "reason-reject",
            "permission-reject-once-keep-running",
        ),
        204,
    )
    .await;
    let perm_reason = until(&mut feed, "permission.asked").await["id"]
        .as_str()
        .unwrap()
        .to_owned();
    status(
        api(
            &s,
            Method::POST,
            &format!("/api/session/{sid}/permission/{perm_reason}/reply"),
        )
        .json(&json!({"decision":"reject","message":"  Use linebreak version instead\n"})),
        204,
    )
    .await;
    assert_eq!(
        until(&mut feed, "session.execution.interrupted").await["reason"],
        "superseded"
    );
    until(&mut feed, "session.inbox.delivered").await;
    until(&mut feed, "session.execution.succeeded").await;
    let answers = fs::read_to_string(Path::new(&f.root()).join("answers.jsonl")).unwrap();
    let last_answer: Value = serde_json::from_str(answers.lines().last().unwrap()).unwrap();
    assert_eq!(
        last_answer["result"],
        json!({"outcome":{"outcome":"selected","optionId":"no"}})
    );
    let users = messages(&s, &sid)
        .await
        .into_iter()
        .filter(|m| m["type"] == "user")
        .map(|m| m["text"].as_str().unwrap().to_owned())
        .collect::<Vec<_>>();
    assert_eq!(
        users,
        [
            "Use linebreak version instead",
            "permission-reject-once-keep-running",
            "permission-reject-once",
        ]
    );
    drop(feed);
    drop(s);

    // 2. Steering-capable harness: non-empty rejection reason steers the live turn directly.
    let f = Fixture::new();
    configured(&f, "steer");
    let s = f.start(false);
    let sid = create(&s, &f).await;
    let mut feed = Feed::connect(&s).await;
    status(
        prompt(
            &s,
            &sid,
            "steer-reject",
            "permission-reject-once-keep-running",
        ),
        204,
    )
    .await;
    let perm_steer = until(&mut feed, "permission.asked").await["id"]
        .as_str()
        .unwrap()
        .to_owned();
    status(
        api(
            &s,
            Method::POST,
            &format!("/api/session/{sid}/permission/{perm_steer}/reply"),
        )
        .json(&json!({"decision":"reject","message":"Use --check instead"})),
        204,
    )
    .await;
    until(&mut feed, "session.inbox.delivered").await;
    let users = messages(&s, &sid)
        .await
        .into_iter()
        .filter(|m| m["type"] == "user")
        .map(|m| m["text"].as_str().unwrap().to_owned())
        .collect::<Vec<_>>();
    assert_eq!(
        users,
        ["Use --check instead", "permission-reject-once-keep-running"]
    );
    let rpc_log = fs::read_to_string(Path::new(&f.root()).join("rpc.jsonl")).unwrap();
    let methods = rpc_log
        .lines()
        .map(|line| serde_json::from_str::<Value>(line).unwrap())
        .collect::<Vec<_>>();
    assert_eq!(
        methods
            .iter()
            .filter(|m| m["method"] == "session/steer")
            .count(),
        1
    );
    assert!(!methods.iter().any(|m| m["method"] == "session/cancel"));
}
