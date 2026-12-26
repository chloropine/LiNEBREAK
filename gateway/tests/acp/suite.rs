use super::*;
use base64::engine::general_purpose::STANDARD as BASE64;

fn configured(f: &Fixture, profile: &str) {
    let exe = Path::new(env!("CARGO_MANIFEST_DIR")).join("tests/acp/agent.py");
    let source = if profile == "scanner" {
        "scanner={format='json_index',path='index.json'}"
    } else {
        ""
    };
    let text = format!(
        "[harnesses.codex]\ncommand='/usr/bin/python3'\nargs=[{:?},{profile:?},{:?}]\nworkspace_roots=['work']\n{source}\n[harnesses.absent]\ncommand='missing-binary'\n",
        exe,
        f.root()
    );
    f.write(AUTH, &text, "http://desk.test");
}
fn api(s: &Server, m: Method, path: &str) -> RequestBuilder {
    s.raw(m, path)
        .bearer_auth("bear")
        .header("X-Linebreak-Harness", "codex")
}
async fn sessions(s: &Server) -> Vec<Value> {
    json_body(api(s, Method::GET, "/api/session")).await["data"]
        .as_array()
        .unwrap()
        .clone()
}
async fn open(s: &Server, id: &str) -> Value {
    json_body(api(s, Method::GET, &format!("/api/session/{id}"))).await["data"].clone()
}
async fn messages(s: &Server, id: &str) -> Vec<Value> {
    json_body(api(s, Method::GET, &format!("/api/session/{id}/message"))).await["data"]
        .as_array()
        .unwrap()
        .clone()
}
async fn create(s: &Server, f: &Fixture) -> String {
    let res = json_body(
        api(s, Method::POST, "/api/session")
            .json(&json!({"id":"ses_native","location":{"directory":f.root()}})),
    )
    .await;
    res["data"]["id"].as_str().unwrap().into()
}
fn prompt(s: &Server, sid: &str, mid: &str, text: &str) -> RequestBuilder {
    api(s, Method::POST, &format!("/api/session/{sid}/prompt"))
        .json(&json!({"id":mid,"text":text,"metadata":{"displayText":"phone text"}}))
}
async fn event(feed: &mut Feed) -> Value {
    let v: Value =
        serde_json::from_str(feed.frame().await.strip_prefix("data: ").unwrap()).unwrap();
    assert_eq!(v["data"]["harnessID"], "codex");
    v
}
#[tokio::test]
async fn live_projection_and_replay() {
    let f = Fixture::new();
    configured(&f, "normal");
    let s = f.start(false);
    let imported = sessions(&s).await;
    assert_eq!(imported.len(), 1);
    let sid = imported[0]["id"].as_str().unwrap();
    assert_eq!(imported[0]["time"]["updated"], 1735787045000i64);
    // The catalog read joins the startup probe before we inspect its capabilities.
    let models = json_body(api(&s, Method::GET, "/api/model")).await;
    assert_eq!(models["data"].as_array().unwrap().len(), 2);
    let registry = json_body(s.get("/api/harnesses")).await;
    assert_eq!(registry["data"].as_array().unwrap().len(), 1);
    assert_eq!(registry["data"][0]["name"], "Codex");
    assert_eq!(
        registry["data"][0]["capabilities"],
        json!([
            "agents",
            "commands",
            "create",
            "discover",
            "forms",
            "models",
            "permissions",
            "resume"
        ])
    );
    assert_eq!(
        json_body(api(&s, Method::GET, "/api/session/active")).await["data"],
        json!({})
    );
    let projects = json_body(api(&s, Method::GET, "/api/project")).await;
    let projects = projects.as_array().unwrap();
    let preexisting = projects
        .iter()
        .find(|p| p["canonical"] == format!("{}/sub", f.root()))
        .unwrap();
    assert_eq!(preexisting["deletableFolder"], true);
    let workspace = projects
        .iter()
        .find(|p| p["canonical"] == f.root())
        .unwrap();
    assert_eq!(workspace["deletableFolder"], false);
    let mut feed = Feed::connect(&s).await;
    assert_eq!(open(&s, sid).await["readOnly"], false);
    let history = messages(&s, sid).await;
    assert_eq!(history.len(), 4);
    let created = create(&s, &f).await;
    assert_eq!(
        event(&mut feed).await["type"],
        "session.created",
        "replay leaked an SSE event"
    );
    assert_eq!(create(&s, &f).await, created);
    status(prompt(&s, &created, "msg_phone", "stream"), 204).await;
    let mut streamed = vec![];
    loop {
        let v = event(&mut feed).await;
        let done = v["type"] == "session.execution.succeeded";
        streamed.push(v);
        if done {
            break;
        }
    }
    let rows = messages(&s, &created).await;
    assert_eq!(rows.len(), 3);
    assert_eq!(rows[2]["id"], "msg_phone");
    assert_eq!(rows[2]["text"], "stream");
    let a = &rows[1];
    let parts = a["content"].as_array().unwrap();
    assert_eq!(parts.len(), 3);
    assert_eq!(parts[0]["ordinal"], 0);
    assert_eq!(parts[1]["ordinal"], 0);
    for (kind, part) in [("reasoning", &parts[0]), ("text", &parts[1])] {
        let text: String = streamed
            .iter()
            .filter(|v| v["type"] == format!("session.{kind}.delta"))
            .map(|v| {
                assert_eq!(v["data"]["assistantMessageID"], a["id"]);
                assert_eq!(v["data"]["partID"], part["id"]);
                v["data"]["delta"].as_str().unwrap()
            })
            .collect();
        assert_eq!(text, part["text"]);
    }
    assert_eq!(parts[2]["state"]["status"], "completed");
    assert!(
        parts[2]["state"]["metadata"]["files"][0]["patch"]
            .as_str()
            .unwrap()
            .contains("-old\n+new")
    );
    let success: Vec<_> = streamed
        .iter()
        .filter(|v| v["type"] == "session.tool.success")
        .collect();
    assert_eq!(success.len(), 1);
    assert_eq!(success[0]["data"]["id"], parts[2]["id"]);
    assert_eq!(open(&s, &created).await["title"], "Updated");
    status(
        api(&s, Method::POST, "/api/session/ses_native/model")
            .json(&json!({"model":{"id":"family/large","providerID":"family"}})),
        204,
    )
    .await;
    status(
        api(&s, Method::POST, "/api/session/ses_native/agent").json(&json!({"agent":"read"})),
        204,
    )
    .await;
    assert_eq!(open(&s, &created).await["agent"], "read");
    assert_eq!(
        json_body(api(&s, Method::GET, "/api/model/default")).await["data"]["modelID"],
        "family/large"
    );
    drop(feed);
    drop(s);
    let s = f.start(false);
    assert_eq!(messages(&s, sid).await, history);
    let replayed = messages(&s, &created).await;
    assert_eq!(replayed.len(), 3);
    assert_eq!(replayed[2]["id"], "msg_phone");
    assert_eq!(replayed[2]["metadata"]["displayText"], "phone text");
    assert_eq!(replayed[1]["id"], a["id"]);
    assert_eq!(replayed[1]["content"][0]["id"], parts[0]["id"]);
    drop(s);
    fs::write(f.dir.path().join("work/fail-load"), "").unwrap();
    let s = f.start(false);
    assert_eq!(messages(&s, &created).await, replayed);
}
#[tokio::test]
async fn startup_caches_each_models_own_effort_options_without_a_catalog_request() {
    // Exercise both response-delivered and notification-delivered ACP config options.
    for profile in ["variants", "variants-event"] {
        let f = Fixture::new();
        configured(&f, profile);
        let s = f.start(false);
        let stored = timeout(WATCHDOG, async {
            let db = f.db();
            loop {
                let mut stmt = db.prepare("SELECT items FROM location_catalogs WHERE harness_id='codex' AND directory=? AND kind='model_inventory'").unwrap();
                let rows = stmt.query_map([f.root()], |r| r.get::<_, String>(0)).unwrap();
                for raw in rows {
                    let inventory: Value = serde_json::from_str(&raw.unwrap()).unwrap();
                    if inventory["modelVariants"].as_object().is_some_and(|variants| variants.len() == 3) {
                        return inventory;
                    }
                }
                tokio::task::yield_now().await;
            }
        }).await.expect("startup should warm models before any client read");
        assert_eq!(
            stored["modelVariants"],
            json!({
                "family/small": ["low","medium"],
                "family/large": ["high","max"],
                "family/plain": [],
            })
        );
        let models = json_body(api(&s, Method::GET, "/api/model")).await;
        assert_eq!(
            models["data"][0]["variants"],
            json!([{"id":"low"},{"id":"medium"}])
        );
        assert_eq!(
            models["data"][1]["variants"],
            json!([{"id":"high"},{"id":"max"}])
        );
        assert!(models["data"][2].get("variants").is_none());
        let default = json_body(api(&s, Method::GET, "/api/model/default")).await;
        assert_eq!(default["data"]["modelID"], "family/small");
        assert_eq!(sessions(&s).await.len(), 1);
        assert_eq!(
            f.db()
                .query_row(
                    "SELECT count(*) FROM sessions WHERE gateway_created=1",
                    [],
                    |r| r.get::<_, u32>(0)
                )
                .unwrap(),
            0
        );
        let calls = fs::read_to_string(Path::new(&f.root()).join("rpc.jsonl")).unwrap();
        assert_eq!(calls.matches("\"method\": \"session/new\"").count(), 1);
        assert!(!calls.contains("\"method\": \"session/prompt\""));
    }
}

#[tokio::test]
async fn model_variants_follow_acp_selection_and_outlive_sessions() {
    let f = Fixture::new();
    configured(&f, "variants");
    let s = f.start(false);
    let sid = create(&s, &f).await;
    assert_eq!(open(&s, &sid).await["model"]["variant"], "low");
    drop(s);
    f.db().execute_batch(
        "UPDATE location_catalogs SET items=json_remove(items,'$.modelVariants') WHERE kind='model_inventory';
         PRAGMA user_version=6;",
    ).unwrap();
    let s = f.start(false);
    let initial = json_body(api(&s, Method::GET, "/api/model")).await;
    assert_eq!(
        initial["data"][0]["variants"],
        json!([{"id":"low"},{"id":"medium"}])
    );
    assert_eq!(
        initial["data"][1]["variants"],
        json!([{"id":"high"},{"id":"max"}])
    );
    assert!(initial["data"][2].get("variants").is_none());

    let mut feed = Feed::connect(&s).await;
    let selected = json!({"id":"family/large","providerID":"family","variant":"max"});
    let route = format!("/api/session/{sid}/model");
    status(
        api(&s, Method::POST, &route).json(&json!({"model":selected})),
        204,
    )
    .await;
    loop {
        let v = event(&mut feed).await;
        if v["type"] == "session.model.selected" && v["data"]["model"] == selected {
            break;
        }
    }
    assert_eq!(open(&s, &sid).await["model"], selected);
    let log = fs::read_to_string(Path::new(&f.root()).join("rpc.jsonl")).unwrap();
    let native: String = f
        .db()
        .query_row("SELECT native FROM sessions WHERE id=?", [&sid], |r| {
            r.get(0)
        })
        .unwrap();
    let changes = log
        .lines()
        .map(|line| serde_json::from_str::<Value>(line).unwrap())
        .filter(|rpc| {
            rpc["method"] == "session/set_config_option" && rpc["params"]["sessionId"] == native
        })
        .map(|rpc| rpc["params"].clone())
        .collect::<Vec<_>>();
    assert_eq!(
        changes,
        [
            json!({"sessionId":native,"configId":"engine","value":"family/large"}),
            json!({"sessionId":native,"configId":"reasoning_effort","value":"max"}),
        ]
    );
    status(
        api(&s, Method::POST, &route).json(&json!({"model":{
            "id":"family/large","providerID":"family","variant":"low"
        }})),
        501,
    )
    .await;

    drop(feed);
    drop(s);
    let s = f.start(false);
    assert_eq!(open(&s, &sid).await["model"], selected);
    let mut feed = Feed::connect(&s).await;
    status(prompt(&s, &sid, "msg_effort", "native-effort-update"), 204).await;
    while event(&mut feed).await["type"] != "session.execution.succeeded" {}
    assert_eq!(open(&s, &sid).await["model"]["variant"], "high");

    for row in sessions(&s).await {
        status(
            api(
                &s,
                Method::DELETE,
                &format!("/api/session/{}", row["id"].as_str().unwrap()),
            ),
            204,
        )
        .await;
    }
    drop(feed);
    drop(s);
    let s = f.start(false);
    assert!(sessions(&s).await.is_empty());
    let models = json_body(api(&s, Method::GET, "/api/model")).await;
    assert_eq!(
        models["data"][0]["variants"],
        json!([{"id":"low"},{"id":"medium"}])
    );
    assert_eq!(
        models["data"][1]["variants"],
        json!([{"id":"high"},{"id":"max"}])
    );
    assert!(models["data"][2].get("variants").is_none());
}

#[tokio::test]
async fn scanner_and_tombstones() {
    let f = Fixture::new();
    configured(&f, "scanner");
    fs::write(f.dir.path().join("work/index.json"),json!([{"sessionId":"scan","cwd":f.root(),"updates":[{"sessionUpdate":"user_message_chunk","content":{"type":"text","text":"saved"}}]},{"sessionId":"escape","cwd":"/"}]).to_string()).unwrap();
    let s = f.start(false);
    let rows = sessions(&s).await;
    assert_eq!(rows.len(), 1);
    let sid = rows[0]["id"].as_str().unwrap();
    assert_eq!(rows[0]["readOnly"], true);
    assert_eq!(messages(&s, sid).await[0]["text"], "saved");
    assert_eq!(
        status(prompt(&s, sid, "m", "no"), 409)
            .await
            .json::<Value>()
            .await
            .unwrap()["_tag"],
        "SessionReadOnly"
    );
    status(api(&s, Method::DELETE, &format!("/api/session/{sid}")), 204).await;
    assert!(sessions(&s).await.is_empty());
}
#[tokio::test]
async fn cancel_crash_and_malformed_stdout() {
    let f = Fixture::new();
    configured(&f, "normal");
    let s = f.start(false);
    let sid = create(&s, &f).await;
    for (text, end) in [
        ("wait", "interrupted"),
        ("crash", "failed"),
        ("malformed", "failed"),
    ] {
        let mut feed = Feed::connect(&s).await;
        status(prompt(&s, &sid, text, text), 204).await;
        if text == "wait" {
            while event(&mut feed).await["type"] != "session.text.delta" {}
            status(prompt(&s, &sid, "second", "wait"), 409).await;
            let response = json_body(api(
                &s,
                Method::POST,
                "/api/session/ses_native/interrupt?resume=true",
            ))
            .await;
            assert_eq!(response["interrupted"], true);
        }
        let terminal = format!("session.execution.{end}");
        while event(&mut feed).await["type"] != terminal {}
        assert_eq!(
            json_body(api(&s, Method::GET, "/api/session/active")).await["data"],
            json!({})
        );
        let rows = messages(&s, &sid).await;
        assert_eq!(
            rows[0]["outcome"],
            if end == "interrupted" {
                "cancelled"
            } else {
                "failed"
            }
        );
    }
}
#[tokio::test]
async fn busy_owner_and_unsupported_version() {
    let f = Fixture::new();
    configured(&f, "busy");
    let s = f.start(false);
    let sid = sessions(&s).await[0]["id"].as_str().unwrap().to_owned();
    assert_eq!(open(&s, &sid).await["readOnly"], true);
    status(prompt(&s, &sid, "m", "no"), 409).await;
    drop(s);
    configured(&f, "wrong-version");
    let s = f.start(false);
    let res = status(
        api(&s, Method::POST, "/api/session").json(&json!({"location":{"directory":f.root()}})),
        503,
    )
    .await;
    assert_eq!(
        res.json::<Value>().await.unwrap()["_tag"],
        "HarnessUnavailable"
    );
}

#[tokio::test]
async fn resume_without_replay_keeps_local_history() {
    let f = Fixture::new();
    configured(&f, "normal");
    let s = f.start(false);
    let imported = sessions(&s).await;
    let sid = imported[0]["id"].as_str().unwrap();
    let before = messages(&s, sid).await;
    drop(s);
    configured(&f, "resume");
    let s = f.start(false);
    assert_eq!(messages(&s, sid).await, before);
    let calls = fs::read_to_string(f.dir.path().join("work/rpc.jsonl")).unwrap();
    assert!(
        calls
            .lines()
            .map(|l| serde_json::from_str::<Value>(l).unwrap())
            .any(|c| c["method"] == "session/resume" && c["params"]["sessionId"] == "existing")
    );
    status(
        api(&s, Method::POST, &format!("/api/session/{sid}/compact")).json(&json!({})),
        501,
    )
    .await;
}

#[tokio::test]
async fn native_auth_and_stop_reasons() {
    let f = Fixture::new();
    configured(&f, "auth");
    let s = f.start(false);
    assert!(sessions(&s).await.is_empty());
    assert_eq!(
        json_body(s.get("/api/harnesses")).await["data"][0]["status"],
        "auth_required"
    );
    let r = status(
        api(&s, Method::POST, "/api/session").json(&json!({"location":{"directory":f.root()}})),
        503,
    )
    .await;
    assert_eq!(
        r.json::<Value>().await.unwrap()["_tag"],
        "HarnessAuthRequired"
    );
    drop(s);
    configured(&f, "normal");
    let s = f.start(false);
    let sid = create(&s, &f).await;
    for reason in ["refusal", "max_tokens", "max_turn_requests"] {
        let mut feed = Feed::connect(&s).await;
        status(prompt(&s, &sid, reason, reason), 204).await;
        while event(&mut feed).await["type"] != "session.execution.failed" {}
        let rows = messages(&s, &sid).await;
        assert_eq!(rows[0]["error"]["type"], reason);
        assert_eq!(rows[1]["error"]["type"], reason);
    }
}

#[path = "interactive.rs"]
mod interactive;

#[path = "catalogs.rs"]
mod catalogs;

#[tokio::test]
async fn opencode_catalog_precedes_first_session() {
    let f = Fixture::new();
    configured(&f, "empty-opencode");
    let config = fs::read_to_string(f.config()).unwrap();
    fs::write(
        f.config(),
        config.replace("[harnesses.codex]", "[harnesses.opencode]"),
    )
    .unwrap();
    let s = f.start(false);
    let get = |path| {
        s.raw(Method::GET, path)
            .bearer_auth("bear")
            .header("X-Linebreak-Harness", "opencode")
    };
    assert_eq!(
        json_body(get("/api/model/default")).await["data"]["modelID"],
        "family/small"
    );
    assert_eq!(
        json_body(get("/api/model")).await["data"]
            .as_array()
            .unwrap()
            .len(),
        2
    );
    assert_eq!(json_body(get("/api/agent")).await["data"][0]["id"], "build");
    assert_eq!(json_body(get("/api/session")).await["data"], json!([]));
    let calls = fs::read_to_string(Path::new(&f.root()).join("rpc.jsonl")).unwrap();
    assert_eq!(calls.matches("\"method\": \"session/new\"").count(), 1);
    assert_eq!(calls.matches("\"method\": \"session/delete\"").count(), 1);
}

#[tokio::test]
async fn antigravity_inventory_survives_deleting_every_session_and_warms_an_empty_location() {
    let f = Fixture::new();
    configured(&f, "antigravity-catalog");
    let config = fs::read_to_string(f.config()).unwrap();
    fs::write(
        f.config(),
        config.replace("[harnesses.codex]", "[harnesses.antigravity]"),
    )
    .unwrap();
    let request = |s: &Server, method, path: &str| {
        s.raw(method, path)
            .bearer_auth("bear")
            .header("X-LiNEBREAK-Harness", "antigravity")
    };
    let s = f.start(false);
    json_body(
        request(&s, Method::POST, "/api/session")
            .json(&json!({"id":"ses_gy","location":{"directory":f.root()}})),
    )
    .await;
    let model_list: Value = json_body(request(&s, Method::GET, "/api/model")).await;
    let agent_list: Value = json_body(request(&s, Method::GET, "/api/agent")).await;
    assert_eq!(model_list["data"][0]["modelID"], "family/small");
    assert_eq!(agent_list["data"][0]["id"], "build");
    drop(s);

    // Reproduce a v4 database with a populated session but no durable model/agent rows.
    f.db()
        .execute_batch(
            "DELETE FROM location_catalogs WHERE kind IN ('model_inventory','agent_inventory');
         DROP TABLE project_tombstones;
         DROP TABLE deleted_project_sessions;
         ALTER TABLE sessions DROP COLUMN gateway_created;
         PRAGMA user_version=4;",
        )
        .unwrap();
    let s = f.start(false);
    status(request(&s, Method::DELETE, "/api/session/ses_gy"), 204).await;
    assert_eq!(
        json_body(request(&s, Method::GET, "/api/session")).await["data"],
        json!([])
    );
    drop(s);
    let s = f.start(false);
    assert_eq!(
        json_body(request(&s, Method::GET, "/api/model")).await,
        model_list
    );
    assert_eq!(
        json_body(request(&s, Method::GET, "/api/agent")).await,
        agent_list
    );
    let calls = || fs::read_to_string(Path::new(&f.root()).join("rpc.jsonl")).unwrap();
    let before = calls().matches("\"method\": \"session/new\"").count();
    let closed = calls().matches("\"method\": \"session/close\"").count();
    let location = [("location[directory]", format!("{}/sub", f.root()))];
    let (model, agent) = tokio::join!(
        json_body(request(&s, Method::GET, "/api/model").query(&location)),
        json_body(request(&s, Method::GET, "/api/agent").query(&location)),
    );
    assert_eq!(model, model_list);
    assert_eq!(agent, agent_list);
    assert_eq!(
        json_body(request(&s, Method::GET, "/api/session")).await["data"],
        json!([])
    );
    assert_eq!(
        calls().matches("\"method\": \"session/new\"").count(),
        before + 1
    );
    assert_eq!(
        calls().matches("\"method\": \"session/close\"").count(),
        closed + 1
    );
    assert_eq!(calls().matches("\"method\": \"session/delete\"").count(), 0);
    assert_eq!(
        json_body(request(&s, Method::GET, "/api/command").query(&location)).await["data"][0]["name"],
        "explain"
    );
}

#[tokio::test]
async fn project_deletion_without_sessions_leaves_acp_workers_and_history_alone() {
    let f = Fixture::new();
    configured(&f, "delete-project");
    let s = f.start(false);
    let sid = create(&s, &f).await;
    let sessions_before = sessions(&s).await;
    assert_eq!(sessions_before.len(), 2);
    let project = json_body(api(&s, Method::GET, "/api/project")).await[0]["id"]
        .as_str()
        .unwrap()
        .to_owned();
    let mut feed = Feed::connect(&s).await;
    status(prompt(&s, &sid, "msg_run", "wait"), 204).await;
    while event(&mut feed).await["type"] != "session.step.streamed" {}
    status(
        api(
            &s,
            Method::DELETE,
            &format!("/api/project/{project}?deleteSessions=false"),
        ),
        204,
    )
    .await;
    assert_eq!(
        event(&mut feed).await,
        json!({"type":"project.deleted","data":{"harnessID":"codex","id":project}})
    );
    assert_eq!(
        json_body(api(&s, Method::GET, "/api/project")).await,
        json!([])
    );
    let mut before_ids = sessions_before
        .iter()
        .map(|s| s["id"].clone())
        .collect::<Vec<_>>();
    let mut after_ids = sessions(&s)
        .await
        .iter()
        .map(|s| s["id"].clone())
        .collect::<Vec<_>>();
    before_ids.sort_unstable_by(|a, b| a.as_str().cmp(&b.as_str()));
    after_ids.sort_unstable_by(|a, b| a.as_str().cmp(&b.as_str()));
    assert_eq!(after_ids, before_ids);
    let db = f.db();
    assert!(
        db.query_row(
            "SELECT active IS NOT NULL FROM sessions WHERE id=?",
            [&sid],
            |r| r.get::<_, bool>(0)
        )
        .unwrap()
    );
    assert!(
        db.query_row(
            "SELECT EXISTS(SELECT 1 FROM messages WHERE session_id=? AND id='msg_run')",
            [&sid],
            |r| r.get::<_, bool>(0)
        )
        .unwrap()
    );
    let calls = fs::read_to_string(Path::new(&f.root()).join("rpc.jsonl")).unwrap();
    let native: String = db
        .query_row("SELECT native FROM sessions WHERE id=?", [&sid], |r| {
            r.get(0)
        })
        .unwrap();
    for method in ["session/cancel", "session/close", "session/delete"] {
        assert!(
            !calls
                .lines()
                .map(|line| serde_json::from_str::<Value>(line).unwrap())
                .any(|rpc| rpc["method"] == method && rpc["params"]["sessionId"] == native)
        );
    }
}

#[tokio::test]
async fn project_deletion_with_sessions_cancels_work_and_attempts_all_native_deletions() {
    let f = Fixture::new();
    configured(&f, "delete-project");
    let s = f.start(false);
    let sid = create(&s, &f).await;
    let native: String = f
        .db()
        .query_row("SELECT native FROM sessions WHERE id=?", [&sid], |r| {
            r.get(0)
        })
        .unwrap();
    let mut session_ids = sessions(&s)
        .await
        .into_iter()
        .map(|s| s["id"].as_str().unwrap().to_owned())
        .collect::<Vec<_>>();
    session_ids.sort();
    assert_eq!(session_ids.len(), 2);
    let project = json_body(api(&s, Method::GET, "/api/project")).await[0]["id"]
        .as_str()
        .unwrap()
        .to_owned();
    let mut feed = Feed::connect(&s).await;
    status(prompt(&s, &sid, "msg_run", "wait"), 204).await;
    while event(&mut feed).await["type"] != "session.step.streamed" {}
    status(
        api(
            &s,
            Method::DELETE,
            &format!("/api/project/{project}?deleteFolder=false&deleteSessions=true"),
        ),
        204,
    )
    .await;
    assert!(Path::new(&f.root()).is_dir());
    assert_eq!(
        event(&mut feed).await["type"],
        "session.execution.interrupted"
    );
    for id in &session_ids {
        let deleted = event(&mut feed).await;
        assert_eq!(deleted["type"], "session.deleted");
        assert_eq!(deleted["data"]["sessionID"], *id);
    }
    let removed = event(&mut feed).await;
    assert_eq!(removed["type"], "project.deleted");
    assert_eq!(removed["data"]["id"], project);
    assert!(sessions(&s).await.is_empty());
    assert_eq!(
        json_body(api(&s, Method::GET, "/api/project")).await,
        json!([])
    );
    let calls = fs::read_to_string(Path::new(&f.root()).join("rpc.jsonl")).unwrap();
    let calls = calls
        .lines()
        .map(|line| serde_json::from_str::<Value>(line).unwrap())
        .collect::<Vec<_>>();
    assert!(
        calls
            .iter()
            .any(|rpc| rpc["method"] == "session/cancel" && rpc["params"]["sessionId"] == native)
    );
    let mut deleted = calls
        .iter()
        .filter(|rpc| {
            rpc["method"] == "session/delete"
                && (rpc["params"]["sessionId"] == native
                    || rpc["params"]["sessionId"] == "existing")
        })
        .map(|rpc| rpc["params"]["sessionId"].as_str().unwrap())
        .collect::<Vec<_>>();
    deleted.sort_unstable();
    assert_eq!(deleted, [native.as_str(), "existing"]);
    let db = f.db();
    assert_eq!(
        db.query_row("SELECT count(*) FROM sessions", [], |r| r.get::<_, u32>(0))
            .unwrap(),
        0
    );
    for native in [native.as_str(), "existing"] {
        assert!(
            db.query_row(
                "SELECT EXISTS(SELECT 1 FROM tombstones WHERE harness_id='codex' AND native=?)",
                [native],
                |r| r.get::<_, bool>(0)
            )
            .unwrap()
        );
    }
    for id in &session_ids {
        assert!(
            db.query_row(
                "SELECT EXISTS(SELECT 1 FROM deleted_project_sessions WHERE id=?)",
                [id],
                |r| r.get::<_, bool>(0)
            )
            .unwrap()
        );
    }
    drop(s);
    let s = f.start(false);
    assert!(sessions(&s).await.is_empty());
    assert_eq!(
        json_body(api(&s, Method::GET, "/api/project")).await,
        json!([])
    );
    status(
        api(&s, Method::POST, "/api/session")
            .json(&json!({"id":sid,"location":{"directory":f.root()}})),
        409,
    )
    .await;
    assert!(sessions(&s).await.is_empty());
}

#[tokio::test]
async fn codex_active_writer_keeps_harness_ready_and_exposes_read_only_history() {
    let f = Fixture::new();
    configured(&f, "codex-active-writer");
    let dir = f.dir.path().join("codex/sessions/2026/12/04");
    fs::create_dir_all(&dir).unwrap();
    let native = "06111111-1111-4111-8111-111111111111";
    let mut rows = vec![
        json!({"type":"session_meta","payload":{"id":native,"cwd":format!("{}/sub",f.root())}}),
    ];
    for reply in ["first reply", "second reply"] {
        rows.push(json!({"type":"response_item","payload":{"type":"message","role":"assistant","content":[{"type":"output_text","text":reply}]}}));
    }
    fs::write(
        dir.join(format!("rollout-2026-12-04-{native}.jsonl")),
        rows.into_iter()
            .map(|r| format!("{r}\n"))
            .collect::<String>()
            + "{",
    )
    .unwrap();
    let s = f.start(false);
    let sid = sessions(&s).await[0]["id"].as_str().unwrap().to_owned();
    assert_eq!(open(&s, &sid).await["readOnly"], true);
    let rows = messages(&s, &sid).await;
    assert_eq!(rows.len(), 2);
    assert_eq!(rows[0]["content"][0]["text"], "second reply");
    assert_eq!(rows[1]["content"][0]["text"], "first reply");
    assert_eq!(messages(&s, &sid).await, rows);
    assert_eq!(
        json_body(s.get("/api/harnesses")).await["data"][0]["status"],
        "ready"
    );
    status(prompt(&s, &sid, "phone", "no"), 409).await;
}

#[tokio::test]
async fn usage_context_model_and_cost_survive_turns_and_restart() {
    let f = Fixture::new();
    configured(&f, "normal");
    let s = f.start(false);
    let sid = create(&s, &f).await;
    let mut feed = Feed::connect(&s).await;
    for (id, text) in [("first", "stream"), ("second", "usage")] {
        status(prompt(&s, &sid, id, text), 204).await;
        while event(&mut feed).await["type"] != "session.execution.succeeded" {}
    }
    let path = format!("/api/session/{sid}/message?order=desc&limit=8");
    let data = json_body(api(&s, Method::GET, &path)).await;
    assert_eq!(
        data["data"][1]["model"],
        json!({"id":"family/small","providerID":"family"})
    );
    assert_eq!(
        data["data"][1]["tokens"],
        json!({"input":12,"output":3,"reasoning":1,"cache":{"read":4,"write":0}})
    );
    assert_eq!(data["data"][4]["tokens"]["input"], 20);
    assert_eq!(
        json_body(api(&s, Method::GET, "/api/model")).await["data"][0]["limit"]["context"],
        100
    );
    assert_eq!(open(&s, &sid).await["cost"], 0.03);
    drop(s);
    let s = f.start(false);
    assert_eq!(open(&s, &sid).await["cost"], 0.03);
    assert_eq!(
        json_body(api(&s, Method::GET, &path)).await["data"][1]["tokens"],
        data["data"][1]["tokens"]
    );
}

#[tokio::test]
async fn cached_usage_backfills_the_latest_replayed_assistant() {
    let f = Fixture::new();
    configured(&f, "normal");
    let s = f.start(false);
    let sid = sessions(&s).await[0]["id"].as_str().unwrap().to_owned();
    {
        f.db()
            .execute(
                r#"UPDATE sessions SET catalog='{"usage":{"used":37,"size":100}}' WHERE id=?"#,
                [&sid],
            )
            .unwrap();
    }
    let page = messages(&s, &sid).await;
    assert_eq!(page[0]["tokens"]["input"], 37);
    assert_eq!(
        page[0]["model"],
        json!({"id":"family/small","providerID":"family"})
    );
}

#[tokio::test]
async fn attachment_only_prompts_dispatch_inline_text_and_owned_uploads() {
    let f = Fixture::new();
    configured(&f, "attachments");
    let config = fs::read_to_string(f.config()).unwrap();
    let upload_dir = f.dir.path().join("private/uploads");
    fs::write(
        f.config(),
        config.replace("[server]", &format!("[server]\nupload_dir={upload_dir:?}")),
    )
    .unwrap();
    let s = f.start(false);
    let sid = create(&s, &f).await;
    let mut feed = Feed::connect(&s).await;
    let route = format!("/api/session/{sid}/prompt");
    status(
        api(&s, Method::POST, &route).json(&json!({"id":"empty","text":" \n"})),
        400,
    )
    .await;
    let pasted = "first line\nsecond line";
    let inline = format!("data:text/plain;base64,{}", BASE64.encode(pasted));
    status(
        api(&s, Method::POST, &route).json(&json!({
            "id":"pasted","text":"","files":[{"uri":inline,"name":"Pasted Text"}]
        })),
        204,
    )
    .await;
    while event(&mut feed).await["type"] != "session.execution.succeeded" {}
    let rows = messages(&s, &sid).await;
    let posted = rows.iter().find(|row| row["id"] == "pasted").unwrap();
    assert_eq!(posted["text"], "");
    assert_eq!(posted["files"][0]["mime"], "text/plain");
    assert_eq!(posted["files"][0]["data"], BASE64.encode(pasted));
    let path = "/tmp/linebreak/uploads/round5a/config.json";
    status(
        api(&s, Method::POST, "/api/experimental/fs/write")
            .query(&[("path", path)])
            .header("Content-Type", "application/octet-stream")
            .body(r#"{"enabled":true}"#),
        200,
    )
    .await;
    let metadata = json!({"attachments":[{"path":path,"mime":"text/plain","name":"config.json"}]});
    status(
        api(&s, Method::POST, &route)
            .json(&json!({"id":"upload","text":" ","metadata":metadata,"delivery":"queue"})),
        204,
    )
    .await;
    while event(&mut feed).await["type"] != "session.execution.succeeded" {}
    let rows = messages(&s, &sid).await;
    let posted = rows.iter().find(|row| row["id"] == "upload").unwrap();
    assert_eq!(posted["metadata"], metadata);
    assert!(posted.get("files").is_none());
    let native = fs::read_to_string(Path::new(&f.root()).join("attachment-history.jsonl")).unwrap();
    let prompts: Vec<Value> = native
        .lines()
        .map(|line| serde_json::from_str(line).unwrap())
        .collect();
    let uri = url::Url::from_file_path(upload_dir.join("round5a/config.json")).unwrap();
    assert_eq!(
        prompts,
        vec![
            json!([{"type":"text","text":pasted}]),
            json!([{"type":"resource_link","uri":uri.as_str(),"name":"config.json","mimeType":"text/plain"}]),
        ]
    );
}

#[tokio::test]
async fn image_attachment_survives_echo_replay_and_upgrade() {
    let f = Fixture::new();
    configured(&f, "attachments");
    let s = f.start(false);
    let sid = create(&s, &f).await;
    let mut feed = Feed::connect(&s).await;
    let png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a0uUAAAAASUVORK5CYII=";
    let metadata = json!({"displayText":"A photo"});
    let inline = format!("data:image/png;base64,{png}");
    status(
        api(&s, Method::POST, &format!("/api/session/{sid}/prompt")).json(&json!({
            "id":"photo","text":"","files":[{"uri":inline,"name":"caption.png"}],"metadata":metadata
        })),
        204,
    )
    .await;
    while event(&mut feed).await["type"] != "session.execution.succeeded" {}
    let row = || async {
        messages(&s, &sid)
            .await
            .into_iter()
            .find(|row| row["id"] == "photo")
            .unwrap()
    };
    let initial = row().await;
    assert_eq!(initial["metadata"], metadata);
    let bytes = BASE64.decode(png).unwrap();
    let file = &initial["files"][0];
    let hash = file["uri"]
        .as_str()
        .unwrap()
        .strip_prefix("media:")
        .unwrap();
    assert_eq!(
        *file,
        json!({"uri":format!("media:{hash}"),"mime":"image/png","bytes":bytes.len(),"width":1,"height":1,"name":"caption.png"})
    );
    let response = api(&s, Method::GET, &format!("/api/experimental/media/{hash}"))
        .send()
        .await
        .unwrap();
    assert_eq!(response.headers()["content-type"], "image/png");
    assert_eq!(&response.bytes().await.unwrap()[..], bytes);
    drop(feed);
    drop(s);
    // Simulate an existing inline image row written before the media migration.
    f.db().execute("UPDATE messages SET body=json_remove(json_set(body,'$.files[0].uri',?1),'$.files[0].mime') WHERE id='photo'",[&inline]).unwrap();
    f.db()
        .execute_batch("PRAGMA user_version=7; DELETE FROM media;")
        .unwrap();
    let s = f.start(false);
    open(&s, &sid).await;
    let rehydrated: Vec<_> = messages(&s, &sid)
        .await
        .into_iter()
        .filter(|row| row["type"] == "user")
        .collect();
    assert_eq!(rehydrated.as_slice(), std::slice::from_ref(&initial));
    status(
        api(&s, Method::GET, &format!("/api/experimental/media/{hash}")),
        200,
    )
    .await;
}

#[tokio::test]
async fn codex_image_markers_recover_on_replay_and_after_upgrade() {
    let f = Fixture::new();
    configured(&f, "attachments");
    fs::write(Path::new(&f.root()).join("codex-image-replay"), "").unwrap();
    let s = f.start(false);
    let sid = create(&s, &f).await;
    let mut feed = Feed::connect(&s).await;
    let text = "Compare these two photos.";
    let first = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a0uUAAAAASUVORK5CYII=";
    let second = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==";
    let photos = [first, second];
    let files: Vec<_> = photos
        .iter()
        .enumerate()
        .map(|(i, data)| json!({"uri":format!("data:image/png;base64,{data}"),"name":format!("photo-{i}.png")}))
        .collect();
    status(
        api(&s, Method::POST, &format!("/api/session/{sid}/prompt")).json(&json!({
            "id":"two-photos","text":text,"files":files,"metadata":{"displayText":text}
        })),
        204,
    )
    .await;
    while event(&mut feed).await["type"] != "session.execution.succeeded" {}
    let user_rows = |rows: Vec<Value>| -> Vec<Value> {
        rows.into_iter()
            .filter(|row| row["type"] == "user")
            .collect()
    };
    let admitted = user_rows(messages(&s, &sid).await).pop().unwrap();
    assert_eq!(admitted["files"].as_array().unwrap().len(), 2);
    drop(feed);
    drop(s);

    let s = f.start(false);
    open(&s, &sid).await;
    assert_eq!(user_rows(messages(&s, &sid).await), vec![admitted.clone()]);
    for (i, data) in photos.iter().enumerate() {
        let uri = admitted["files"][i]["uri"].as_str().unwrap();
        let hash = uri.strip_prefix("media:").unwrap();
        let response = api(&s, Method::GET, &format!("/api/experimental/media/{hash}"))
            .send()
            .await
            .unwrap();
        assert_eq!(response.headers()["content-type"], "image/png");
        assert_eq!(
            response.bytes().await.unwrap().as_ref(),
            BASE64.decode(data).unwrap()
        );
    }
    drop(s);

    // Reproduce the older import layout: the text-only replay preceded the admitted
    // prompt, with an idle marker between them and no native ID on the admitted row.
    let suffix =
        format!("[@image](data:image/png;base64,{first})[@image](data:image/png;base64,{second})");
    let db = f.db();
    db.execute("UPDATE messages SET native=NULL WHERE id='two-photos'", [])
        .unwrap();
    db.execute(
        "INSERT INTO messages(seq,session_id,id,native,body,imported) VALUES(-2,?,'legacy-replay','attachment-user',?,1)",
        rusqlite::params![sid, json!({"id":"legacy-replay","type":"user","text":format!("{text}{suffix}")}).to_string()],
    ).unwrap();
    db.execute(
        "INSERT INTO messages(seq,session_id,id,body) VALUES(-1,?,'legacy-idle',?)",
        rusqlite::params![sid, json!({"id":"legacy-idle","type":"idle"}).to_string()],
    )
    .unwrap();
    db.execute(
        "INSERT INTO messages(seq,session_id,id,native,body,imported) VALUES(-3,?,'native-only','native-only',?,1)",
        rusqlite::params![sid, json!({"id":"native-only","type":"user","text":format!("Earlier photos.{suffix}")}).to_string()],
    ).unwrap();
    drop(db);

    let s = f.start(false);
    // Startup recovery works before the adapter has replayed the session again.
    let restored: Vec<Value> = f.db().prepare(
        "SELECT body FROM messages WHERE session_id=? AND json_extract(body,'$.type')='user' ORDER BY seq",
    ).unwrap().query_map([&sid], |r| r.get::<_, String>(0)).unwrap()
        .map(|r| serde_json::from_str(&r.unwrap()).unwrap()).collect();
    assert_eq!(restored.len(), 2);
    assert_eq!(restored[1], admitted);
    assert_eq!(restored[0]["id"], "native-only");
    assert_eq!(restored[0]["text"], "Earlier photos.");
    for i in 0..photos.len() {
        assert_eq!(restored[0]["files"][i]["uri"], admitted["files"][i]["uri"]);
    }
    assert_eq!(
        f.db()
            .query_row(
                "SELECT native FROM messages WHERE id='two-photos'",
                [],
                |r| r.get::<_, String>(0)
            )
            .unwrap(),
        "attachment-user"
    );
    assert_eq!(user_rows(messages(&s, &sid).await), vec![admitted]);
}

#[tokio::test]
async fn codex_and_opencode_usage_keep_the_latest_context_and_exclude_overlap() {
    for h in ["codex", "opencode"] {
        let f = Fixture::new();
        configured(&f, "normal");
        if h == "opencode" {
            let config = fs::read_to_string(f.config())
                .unwrap()
                .replace("[harnesses.codex]", "[harnesses.opencode]");
            fs::write(f.config(), config).unwrap();
        }
        let s = f.start(false);
        let req = |method, path: &str| {
            s.raw(method, path)
                .bearer_auth("bear")
                .header("X-Linebreak-Harness", h)
        };
        let sid = json_body(
            req(Method::POST, "/api/session")
                .json(&json!({"id":"ses_context","location":{"directory":f.root()}})),
        )
        .await;
        assert_eq!(sid["data"]["id"], "ses_context");
        let mut feed = Feed::connect(&s).await;
        status(
            req(Method::POST, "/api/session/ses_context/prompt")
                .json(&json!({"id":"m","text":format!("{h}-context")})),
            204,
        )
        .await;
        loop {
            let line = feed.frame().await;
            if line.contains("session.execution.succeeded") {
                break;
            }
        }
        let rows = json_body(req(Method::GET, "/api/session/ses_context/message")).await;
        let tokens = &rows["data"][1]["tokens"];
        let total = |tokens: &Value| {
            [
                &tokens["input"],
                &tokens["output"],
                &tokens["reasoning"],
                &tokens["cache"]["read"],
                &tokens["cache"]["write"],
            ]
            .into_iter()
            .map(|n| n.as_u64().unwrap())
            .sum::<u64>()
        };
        assert_eq!(total(tokens), 74);
        assert_eq!(total(&rows["data"][2]["tokens"]), 88);
        assert_eq!(
            json_body(req(Method::GET, "/api/model")).await["data"][0]["limit"]["context"],
            120
        );
        if h == "codex" {
            assert_eq!(
                *tokens,
                json!({"input":36,"output":5,"reasoning":3,"cache":{"read":30,"write":0}})
            );
        }
    }
}

#[tokio::test]
async fn thousands_of_paginated_sessions_keep_api_and_sse_responsive() {
    let f = Fixture::new();
    configured(&f, "many-paginated");
    let s = f.start(false);
    let feed = timeout(WATCHDOG, Feed::connect(&s))
        .await
        .expect("SSE stream must connect during large paginated discovery");
    drop(feed);

    let (info, models, active, archived, list_a, list_b) = timeout(WATCHDOG, async {
        tokio::join!(
            json_body(api(&s, Method::GET, "/api/info")),
            json_body(api(&s, Method::GET, "/api/model")),
            json_body(api(&s, Method::GET, "/api/session/active")),
            json_body(api(
                &s,
                Method::GET,
                "/api/session?parentID=null&archived=true&order=desc&limit=50"
            )),
            json_body(api(
                &s,
                Method::GET,
                "/api/session?parentID=null&archived=false&order=desc&limit=50"
            )),
            json_body(api(
                &s,
                Method::GET,
                "/api/session?parentID=null&archived=false&order=desc&limit=50"
            )),
        )
    })
    .await
    .expect("concurrent gateway endpoints must stay responsive during discovery");
    assert!(info["version"].is_string());
    assert_eq!(models["data"].as_array().unwrap().len(), 2);
    assert_eq!(active["data"], json!({}));
    assert_eq!(archived["data"], json!([]));
    assert!(!list_a["data"].as_array().unwrap().is_empty());
    assert!(!list_b["data"].as_array().unwrap().is_empty());

    let db = f.db();
    timeout(Duration::from_secs(15), async {
        loop {
            let count: u32 = db
                .query_row(
                    "SELECT count(*) FROM sessions WHERE harness_id='codex'",
                    [],
                    |r| r.get(0),
                )
                .unwrap();
            if count == 2500 {
                break;
            }
            tokio::time::sleep(Duration::from_millis(50)).await;
        }
    })
    .await
    .expect("background discovery should import all 2500 sessions");

    assert_eq!(
        db.query_row(
            "SELECT count(*) FROM sessions WHERE title='Probe'",
            [],
            |r| r.get::<_, u32>(0)
        )
        .unwrap(),
        0
    );
    assert!(
        db.query_row(
            "SELECT count(*) FROM tombstones WHERE harness_id='codex'",
            [],
            |r| r.get::<_, u32>(0)
        )
        .unwrap()
            >= 1
    );

    let calls = fs::read_to_string(Path::new(&f.root()).join("rpc.jsonl")).unwrap();
    let list_pids: std::collections::HashSet<u64> = calls
        .lines()
        .map(|line| serde_json::from_str::<Value>(line).unwrap())
        .filter(|rpc| rpc["method"] == "session/list")
        .map(|rpc| rpc["pid"].as_u64().unwrap())
        .collect();
    assert_eq!(list_pids.len(), 1);

    let first_page = json_body(api(
        &s,
        Method::GET,
        "/api/session?parentID=null&archived=false&order=desc&limit=50",
    ))
    .await;
    assert_eq!(first_page["data"].as_array().unwrap().len(), 50);
    assert_eq!(first_page["data"][0]["title"], "Many 2499");
    assert_eq!(first_page["data"][49]["title"], "Many 2450");
    let next = first_page["cursor"]["next"].as_str().unwrap();

    let second_page = json_body(api(
        &s,
        Method::GET,
        &format!("/api/session?limit=50&cursor={next}"),
    ))
    .await;
    assert_eq!(second_page["data"].as_array().unwrap().len(), 50);
    assert_eq!(second_page["data"][0]["title"], "Many 2449");
    assert_eq!(second_page["data"][49]["title"], "Many 2400");

    let searched = json_body(api(
        &s,
        Method::GET,
        "/api/session?parentID=null&archived=false&order=desc&limit=50&search=Many%20000",
    ))
    .await;
    assert_eq!(searched["data"].as_array().unwrap().len(), 10);
    assert_eq!(searched["data"][0]["title"], "Many 0009");
    assert_eq!(searched["data"][9]["title"], "Many 0000");
}

#[tokio::test]
async fn slow_single_shot_session_list_returns_early_and_notifies_on_completion() {
    let f = Fixture::new();
    configured(&f, "slow-many");
    let s = f.start(false);
    let mut feed = timeout(WATCHDOG, Feed::connect(&s))
        .await
        .expect("SSE stream must connect before slow session/list completes");

    let started = Instant::now();
    let early = timeout(
        WATCHDOG,
        json_body(api(
            &s,
            Method::GET,
            "/api/session?parentID=null&archived=false&order=desc&limit=50",
        )),
    )
    .await
    .expect("cold GET /api/session must return boundedly");
    assert!(
        started.elapsed() < Duration::from_millis(3800),
        "returned after {:?}",
        started.elapsed()
    );
    assert!(early["data"].as_array().unwrap().is_empty());

    timeout(Duration::from_secs(10), async {
        while event(&mut feed).await["type"] != "session.created" {}
    })
    .await
    .expect("SSE must emit a refresh event once background discovery imports sessions");

    let refreshed = json_body(api(
        &s,
        Method::GET,
        "/api/session?parentID=null&archived=false&order=desc&limit=50",
    ))
    .await;
    assert_eq!(refreshed["data"].as_array().unwrap().len(), 50);
    assert_eq!(refreshed["data"][0]["title"], "Slow 1999");
    assert_eq!(refreshed["data"][49]["title"], "Slow 1950");
    assert!(refreshed["cursor"]["next"].as_str().is_some());

    let registry = json_body(s.get("/api/harnesses")).await;
    assert_eq!(registry["data"][0]["status"], "ready");
}
