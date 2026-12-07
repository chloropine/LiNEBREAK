use super::*;
use std::os::unix::fs::{PermissionsExt, symlink};

fn append(f: &Fixture, text: &str) {
    use std::io::Write;
    fs::OpenOptions::new()
        .append(true)
        .open(f.config())
        .unwrap()
        .write_all(text.as_bytes())
        .unwrap();
}
#[tokio::test]
async fn catalogs_commands_and_mentions() {
    let f = Fixture::new();
    configured(&f, "catalog");
    let config = fs::read_to_string(f.config()).unwrap().replace(
        "[harnesses.codex]",
        "[harnesses.codex]\nskill_dirs=['.agents/skills']",
    );
    fs::write(f.config(), config).unwrap();
    let skills = Path::new(&f.root()).join(".agents/skills");
    fs::create_dir_all(skills.join("local")).unwrap();
    fs::write(
        skills.join("local/SKILL.md"),
        "---\nname: local\ndescription: >-\n  Local\n  checker\n---\nPrivate instructions",
    )
    .unwrap();
    let foreign = f.dir.path().join("outside");
    fs::create_dir(&foreign).unwrap();
    fs::write(foreign.join("SKILL.md"), "---\nname: outside\n---\n").unwrap();
    symlink(&foreign, skills.join("foreign")).unwrap();
    append(&f, "\n[harnesses.mock]\nworkspace_roots=['outside']\n");
    let s = f.start(true);
    let sid = create(&s, &f).await;
    assert_eq!(
        json_body(api(&s, Method::GET, "/api/command")).await,
        json!({"data":[{"name":"explain","description":"Explain"},{"name":"status","description":"Show the session status"}]})
    );
    let status_path = format!("/api/session/{sid}/command");
    status(
        api(&s, Method::POST, &status_path)
            .json(&json!({"id":"gateway-status","name":"status","text":""})),
        204,
    )
    .await;
    let report = json_body(api(
        &s,
        Method::GET,
        &format!("/api/session/{sid}/message/gateway-status"),
    ))
    .await;
    let text = report["data"]["content"][0]["text"].as_str().unwrap();
    assert!(text.contains("Run: Idle"));
    assert!(!text.contains("native harness plan usage"));
    for (kind, items) in [
        (
            "skill",
            json!([{"id":"review","name":"Review","description":"Review code"},{"id":"local","name":"local","description":"Local checker"}]),
        ),
        (
            "mcp",
            json!([{"name":"issues","status":{"status":"disabled"},"integrationID":"git"}]),
        ),
        (
            "integration",
            json!([{"id":"git","name":"Git","connections":[{"type":"env","name":"GIT_KEY"}]}]),
        ),
    ] {
        let path = format!("/api/{kind}");
        let expected = json!({"data":items,"location":{"directory":f.root()}});
        assert_eq!(json_body(api(&s, Method::GET, &path)).await, expected);
        assert_eq!(
            json_body(api(&s, Method::GET, &path).query(&[("location[directory]", f.root())]))
                .await,
            expected
        );
        assert_eq!(
            json_body(s.get(&path)).await,
            json!({"data":[],"location":{"directory":foreign}})
        );
        status(
            api(&s, Method::GET, &path).query(&[("location[directory]", &foreign)]),
            404,
        )
        .await;
    }
    let reg = json_body(s.get("/api/harnesses")).await;
    let caps = reg["data"]
        .as_array()
        .unwrap()
        .iter()
        .find(|e| e["id"] == "codex")
        .unwrap()["capabilities"]
        .as_array()
        .unwrap();
    for cap in ["commands", "skills", "mcp", "integrations"] {
        assert!(caps.iter().any(|v| v == cap));
    }
    for (action, state) in [("connect", "connected"), ("disconnect", "disabled")] {
        let path = format!("/api/experimental/mcp/issues/{action}");
        assert_eq!(
            status(s.req(Method::POST, &path), 501)
                .await
                .json::<Value>()
                .await
                .unwrap()["_tag"],
            "HarnessCapabilityUnsupported"
        );
        status(api(&s, Method::POST, &path), 204).await;
        assert_eq!(
            json_body(api(&s, Method::GET, "/api/mcp")).await["data"][0]["status"]["status"],
            state
        );
    }

    let base = format!("/api/session/{sid}");
    let command = format!("{base}/command");
    let agent = json!([{"name":"reader","mention":{"text":"@reader","start":0,"end":7}}]);
    let skill = json!([{"id":"review","mention":{"text":"review","start":8,"end":14}}]);
    status(
        api(&s, Method::POST, &command).json(&json!({"name":"missing","text":""})),
        404,
    )
    .await;
    let mut feed = Feed::connect(&s).await;
    status(prompt(&s, &sid, "live", "wait"), 204).await;
    let input = json!({"id":"msg_slash","name":"explain","text":"@reader review","agents":agent,"skills":skill,"delivery":"queue","metadata":{"displayText":"phone"}});
    status(api(&s, Method::POST, &command).json(&input), 204).await;
    assert_eq!(
        json_body(api(&s, Method::GET, &format!("{base}/inbox"))).await["data"][0]["id"],
        "msg_slash"
    );
    json_body(api(&s, Method::POST, &format!("{base}/interrupt"))).await;
    while event(&mut feed).await["type"] != "session.execution.succeeded" {}
    status(api(&s, Method::POST, &command).json(&input), 204).await;
    status(
        api(&s, Method::POST, &format!("{base}/prompt"))
            .json(&json!({"id":"direct","text":"short-direct","skills":skill,"agents":agent})),
        204,
    )
    .await;
    while event(&mut feed).await["type"] != "session.execution.succeeded" {}
    for mid in ["msg_slash", "direct"] {
        let user = json_body(api(&s, Method::GET, &format!("{base}/message/{mid}"))).await;
        assert_eq!(user["data"]["metadata"]["agents"], agent);
        assert_eq!(user["data"]["metadata"]["skills"], skill);
        if mid == "msg_slash" {
            assert_eq!(user["data"]["metadata"]["displayText"], "phone");
        }
    }
    let log = fs::read_to_string(Path::new(&f.root()).join("rpc.jsonl")).unwrap();
    let calls = log
        .lines()
        .map(|l| serde_json::from_str::<Value>(l).unwrap())
        .filter(|v| v["method"] == "session/prompt")
        .collect::<Vec<_>>();
    assert_eq!(calls.len(), 3);
    for (call, text) in calls[1..]
        .iter()
        .zip(["/explain @reader review", "short-direct"])
    {
        let block = &call["params"]["prompt"][0];
        assert_eq!(block["text"], text);
        assert_eq!(
            block["_meta"]["cc.linebreak/mentions"],
            json!({"agents":agent,"skills":skill})
        );
    }
    status(api(&s, Method::DELETE, &base), 204).await;
    drop(s);
    let s = f.start(true);
    assert_eq!(
        json_body(api(&s, Method::GET, "/api/command")).await["data"][0]["name"],
        "explain"
    );
    assert_eq!(
        json_body(
            api(&s, Method::GET, "/api/command")
                .query(&[("location[directory]", format!("{}/sub", f.root()))])
        )
        .await["data"],
        json!([{"name":"status","description":"Show the session status"}])
    );
}

#[tokio::test]
async fn idle_native_informational_commands_stream_and_persist_the_adapters_reply() {
    let f = Fixture::new();
    configured(&f, "native-info");
    let s = f.start(false);
    let sid = create(&s, &f).await;
    let base = format!("/api/session/{sid}");
    let mut feed = Feed::connect(&s).await;
    for (name, expected) in [
        ("status", "Plan usage: 40% used. Resets in 2 hours."),
        ("skills", "Native skills: review, explain."),
    ] {
        let request = || {
            api(&s, Method::POST, &format!("{base}/command")).json(
                &json!({"id":format!("input-{name}"),"name":name,"text":"","delivery":"steer"}),
            )
        };
        status(request(), 204).await;
        let assistant = loop {
            let next = event(&mut feed).await;
            if next["type"] == "session.text.delta" {
                assert_eq!(next["data"]["delta"], expected);
                break next["data"]["assistantMessageID"]
                    .as_str()
                    .unwrap()
                    .to_owned();
            }
        };
        let report = json_body(api(&s, Method::GET, &format!("{base}/message/{assistant}"))).await;
        assert_eq!(report["data"]["content"][0]["text"], expected);
        assert!(report["data"]["metadata"]["gatewayCommand"].is_null());
        while event(&mut feed).await["type"] != "session.execution.succeeded" {}
        status(request(), 204).await;
    }

    let rpc = fs::read_to_string(Path::new(&f.root()).join("rpc.jsonl")).unwrap();
    let calls = rpc
        .lines()
        .map(|line| serde_json::from_str::<Value>(line).unwrap())
        .collect::<Vec<_>>();
    let prompts = calls
        .iter()
        .filter(|r| r["method"] == "session/prompt")
        .map(|r| r["params"]["prompt"][0]["text"].as_str().unwrap())
        .collect::<Vec<_>>();
    assert_eq!(prompts, ["/status", "/skills"]);
}

#[tokio::test]
async fn status_is_immediate_and_slash_commands_cannot_steer_a_turn() {
    let f = Fixture::new();
    configured(&f, "native-info");
    let s = f.start(false);
    let sid = create(&s, &f).await;
    let base = format!("/api/session/{sid}");
    let command = format!("{base}/command");
    let mut feed = Feed::connect(&s).await;
    status(prompt(&s, &sid, "measure", "usage"), 204).await;
    while event(&mut feed).await["type"] != "session.execution.succeeded" {}
    status(prompt(&s, &sid, "running", "permission"), 204).await;
    let permission = loop {
        let next = event(&mut feed).await;
        if next["type"] == "permission.asked" {
            break next["data"]["id"].as_str().unwrap().to_owned();
        }
    };

    status(
        api(&s, Method::POST, &command)
            .json(&json!({"id":"msg_slash","name":"explain","text":"later","delivery":"steer"})),
        204,
    )
    .await;
    loop {
        let next = event(&mut feed).await;
        if next["type"] == "session.inbox.enqueued" {
            assert_eq!(next["data"]["item"]["delivery"], "queue");
            break;
        }
    }
    status(
        api(&s, Method::PATCH, &format!("{base}/inbox/msg_slash"))
            .json(&json!({"delivery":"steer"})),
        409,
    )
    .await;
    let request = || {
        api(&s, Method::POST, &command)
            .json(&json!({"id":"msg_status","name":"/status","text":"","delivery":"steer"}))
    };
    status(request(), 204).await;
    loop {
        let next = event(&mut feed).await;
        if next["type"] == "session.message.content.updated"
            && next["data"]["messageID"] == "msg_status"
        {
            assert_eq!(next["data"]["sessionID"], sid);
            break;
        }
    }
    let report = json_body(api(&s, Method::GET, &format!("{base}/message/msg_status"))).await;
    let text = report["data"]["content"][0]["text"].as_str().unwrap();
    for field in [
        "Harness: Codex",
        "Run: Active",
        &format!("Workspace: {}", f.root()),
        "Model: family/small",
        "Agent / mode: build",
        "Latest context: 20 / 100 tokens",
        "Queued inputs: 1",
        "Send `/status` while idle for native harness plan usage.",
    ] {
        assert!(text.contains(field), "Missing {field} in status snapshot");
    }
    status(request(), 204).await;
    assert_eq!(
        json_body(api(&s, Method::GET, &format!("{base}/inbox"))).await["data"]
            .as_array()
            .unwrap()
            .len(),
        1
    );
    status(
        api(
            &s,
            Method::POST,
            &format!("{base}/permission/{permission}/reply"),
        )
        .json(&json!({"decision":"once","optionID":"a"})),
        204,
    )
    .await;
    let mut turns = vec![];
    while turns.len() < 3 {
        let next = event(&mut feed).await;
        let kind = next["type"].as_str().unwrap();
        if kind.starts_with("session.execution.") {
            if kind == "session.execution.started" {
                assert_eq!(next["data"]["userMessageID"], "msg_slash");
            }
            turns.push(kind.to_owned());
        }
    }
    assert_eq!(
        turns,
        [
            "session.execution.succeeded",
            "session.execution.started",
            "session.execution.succeeded",
        ]
    );
    let rpc = fs::read_to_string(Path::new(&f.root()).join("rpc.jsonl")).unwrap();
    let calls = rpc
        .lines()
        .map(|line| serde_json::from_str::<Value>(line).unwrap())
        .collect::<Vec<_>>();
    assert!(
        !calls
            .iter()
            .any(|r| r["method"] == "session/cancel" || r["method"] == "session/steer")
    );
    let prompts = calls
        .iter()
        .filter(|r| r["method"] == "session/prompt")
        .map(|r| r["params"]["prompt"][0]["text"].as_str().unwrap())
        .collect::<Vec<_>>();
    assert_eq!(prompts, ["usage", "permission", "/explain later"]);
    assert_eq!(
        messages(&s, &sid)
            .await
            .iter()
            .filter(|m| m["id"] == "msg_status")
            .count(),
        1
    );
}
#[tokio::test]
async fn adapter_native_skill_plugin_and_mcp_inventory() {
    let f = Fixture::new();
    configured(&f, "claude-catalog");
    let config = fs::read_to_string(f.config())
        .unwrap()
        .replace("[harnesses.codex]", "[harnesses.claude]");
    fs::write(f.config(), config).unwrap();
    let s = f.start(false);
    let request = |method, path: &str| {
        s.raw(method, path)
            .bearer_auth("bear")
            .header("X-Linebreak-Harness", "claude")
    };
    assert_eq!(
        json_body(s.get("/api/harnesses")).await["data"][0]["name"],
        "Claude"
    );
    json_body(
        request(Method::POST, "/api/session")
            .json(&json!({"id":"ses_native","location":{"directory":f.root()}})),
    )
    .await;
    assert_eq!(
        json_body(request(Method::GET, "/api/skill")).await["data"],
        json!([{"id":"review","name":"review"}])
    );
    assert_eq!(
        json_body(request(Method::GET, "/api/mcp")).await["data"],
        json!([{"name":"issues","status":{"status":"needs_auth"}}])
    );
    assert_eq!(
        json_body(request(Method::GET, "/api/integration")).await["data"],
        json!([{"id":"git","name":"git","connections":[]}])
    );
    status(
        request(Method::POST, "/api/experimental/mcp/issues/connect"),
        501,
    )
    .await;
}
#[tokio::test]
async fn inherited_and_overridden_workspace_roots() {
    let f = Fixture::new();
    let root = f.root();
    // An executable on the fixture PATH exercises default argv and detection.
    let exe = f.dir.path().join("opencode");
    fs::write(
        &exe,
        format!(
            "#!/bin/sh\nexec /usr/bin/python3 '{}' normal '{}'\n",
            Path::new(env!("CARGO_MANIFEST_DIR"))
                .join("tests/acp/agent.py")
                .display(),
            root
        ),
    )
    .unwrap();
    fs::set_permissions(&exe, fs::Permissions::from_mode(0o700)).unwrap();
    fs::create_dir(f.dir.path().join("alternative")).unwrap();
    symlink(
        f.dir.path().join("alternative"),
        Path::new(&root).join("escape"),
    )
    .unwrap();
    f.write(AUTH,"[harnesses.mock]\nworkspace_roots=['alternative']\n[harnesses.off]\ncommand='/bin/true'\nworkspace_roots=[]\n","http://desk.test");
    let content = fs::read_to_string(f.config())
        .unwrap()
        .replace("[server]", "[server]\nworkspace_roots=['work']");
    fs::write(f.config(), content).unwrap();
    let s = f.start(false);
    let req = |h, path: &str| {
        s.raw(Method::GET, path)
            .bearer_auth("bear")
            .header("X-LiNEBREAK-Harness", h)
    };
    assert_eq!(
        json_body(req("opencode", "/api/project")).await[0]["canonical"],
        root
    );
    let sessions = json_body(req("opencode", "/api/session")).await;
    assert_eq!(sessions["data"].as_array().unwrap().len(), 1);
    assert_eq!(
        sessions["data"][0]["location"]["directory"],
        format!("{root}/sub")
    );
    assert_eq!(
        json_body(req("mock", "/api/project")).await[0]["canonical"],
        f.dir.path().join("alternative").to_str().unwrap()
    );
    assert_eq!(json_body(req("off", "/api/project")).await, json!([]));
    // A cached cwd may change after discovery. Recheck it on reads.
    fs::rename(Path::new(&root).join("sub"), Path::new(&root).join("moved")).unwrap();
    symlink(
        f.dir.path().join("alternative"),
        Path::new(&root).join("sub"),
    )
    .unwrap();
    assert_eq!(
        json_body(req("opencode", "/api/session")).await["data"],
        json!([])
    );
    status(
        req("opencode", "/api/skill").query(&[("location[directory]", format!("{root}/escape"))]),
        404,
    )
    .await;
    status(
        req("mock", "/api/fs/list").query(&[("location[directory]", root)]),
        404,
    )
    .await;
}

#[tokio::test]
async fn installed_profile_inventory_combines_initialize_and_read_only_config() {
    let f = Fixture::new();
    configured(&f, "initialize-catalog");
    let codex = f.dir.path().join("codex");
    let skill = codex.join("skills/local-review");
    fs::create_dir_all(&skill).unwrap();
    fs::write(
        skill.join("SKILL.md"),
        "---\nname: local-review\ndescription: Review changes\n---\nPrivate body",
    )
    .unwrap();
    fs::write(
        codex.join("config.toml"),
        r#"
[mcp_servers.docs]
command='example'
env={EXAMPLE_TOKEN='fixture-secret'}
[mcp_servers.off]
enabled=false
[plugins.'tool@catalog']
enabled=true
"#,
    )
    .unwrap();
    fs::write(
        codex.join("auth.json"),
        r#"{"tokens":{"access_token":"fixture-secret","account_id":"fixture-account"}}"#,
    )
    .unwrap();
    let s = f.start(false);
    create(&s, &f).await;
    let mcp = json_body(api(&s, Method::GET, "/api/mcp")).await;
    let skills = json_body(api(&s, Method::GET, "/api/skill")).await;
    let accounts = json_body(api(&s, Method::GET, "/api/integration")).await;
    assert_eq!(
        mcp["data"],
        json!([{"name":"docs","status":{"status":"pending"}},{"name":"off","status":{"status":"disabled"}}])
    );
    assert!(
        skills["data"]
            .as_array()
            .unwrap()
            .iter()
            .any(|row| row["id"] == "native-skill")
    );
    assert!(
        skills["data"]
            .as_array()
            .unwrap()
            .iter()
            .any(|row| row["id"] == "local-review")
    );
    assert_eq!(
        accounts["data"][0]["connections"],
        json!([{"type":"credential","label":"OpenAI","method":"oauth"}])
    );
    assert_eq!(accounts["data"][1]["id"], "tool@catalog");
    let registry = json_body(s.get("/api/harnesses")).await;
    for capability in ["mcp", "integrations", "skills"] {
        assert!(
            registry["data"][0]["capabilities"]
                .as_array()
                .unwrap()
                .iter()
                .any(|c| c == capability)
        );
    }
    for result in [mcp, skills, accounts] {
        assert_eq!(result["location"]["directory"], f.root());
        for omitted in [
            "fixture-secret",
            "fixture-account",
            "Private body",
            "EXAMPLE_TOKEN",
        ] {
            assert!(!result.to_string().contains(omitted));
        }
    }
}
