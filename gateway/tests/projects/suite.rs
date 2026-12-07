use super::*;
use std::os::unix::fs::symlink;

async fn create(s: &Server, parent: &str, name: &str, expected: u16) -> Response {
    status(
        s.req(Method::POST, "/api/project")
            .json(&json!({"parentDirectory":parent,"name":name})),
        expected,
    )
    .await
}

#[tokio::test]
async fn project_creation_validates_scope_and_publishes_the_registered_project() {
    let f = Fixture::new();
    f.write(AUTH, &format!("{MOCK}{OTHER}"), "http://desk.test");
    let s = f.start(true);
    let mut feed = Feed::connect(&s).await;
    let project: Value = create(&s, &f.root(), "  My Project  ", 201)
        .await
        .json()
        .await
        .unwrap();
    let project = &project["data"];
    let directory = Path::new(&f.root()).join("My Project");
    assert!(directory.is_dir());
    assert_eq!(project["canonical"], json!(directory));
    assert_eq!(project["name"], "My Project");
    assert_eq!(project["deletableFolder"], true);
    assert!(
        json_body(s.get("/api/project"))
            .await
            .as_array()
            .unwrap()
            .contains(project)
    );
    let listed_elsewhere = json_body(
        s.raw(Method::GET, "/api/project")
            .bearer_auth("bear")
            .header("X-LiNEBREAK-Harness", "other"),
    )
    .await;
    assert!(!listed_elsewhere.as_array().unwrap().contains(project));
    let event: Value =
        serde_json::from_str(feed.frame().await.strip_prefix("data: ").unwrap()).unwrap();
    assert_eq!(event["type"], "project.updated");
    assert_eq!(event["data"]["harnessID"], "mock");
    let mut scoped = project.clone();
    scoped["harnessID"] = json!("mock");
    assert_eq!(event["data"], scoped);
    for name in [
        "",
        "  ",
        ".",
        "..",
        "../escape",
        "/absolute",
        "sub\\dir",
        "line\nfeed",
    ] {
        create(&s, &f.root(), name, 400).await;
    }
    let outside = f.dir.path();
    create(&s, outside.to_str().unwrap(), "outside", 403).await;
    let alias = Path::new(&f.root()).join("outside");
    symlink(outside, &alias).unwrap();
    create(&s, alias.to_str().unwrap(), "outside", 403).await;
    assert!(!outside.join("outside").exists());
    create(&s, &format!("{}/missing", f.root()), "child", 404).await;
    create(&s, &f.root(), "My Project", 409).await;
    fs::write(Path::new(&f.root()).join("regular-file"), b"keep").unwrap();
    create(&s, &f.root(), "regular-file", 409).await;
}

#[tokio::test]
async fn project_only_deletion_preserves_files_and_reopens_explicitly() {
    let f = Fixture::new();
    f.write(AUTH, &format!("{MOCK}{OTHER}"), "http://desk.test");
    let s = f.start(true);
    let project: Value = create(&s, &f.root(), "child", 201)
        .await
        .json()
        .await
        .unwrap();
    let id = project["data"]["id"].as_str().unwrap();
    let cwd = format!("{}/child", f.root());
    let session = json_body(s.create("ses_child", &cwd)).await;
    assert_eq!(session["data"]["projectID"], id);
    let survivor = Path::new(&cwd).join("keep.txt");
    fs::write(&survivor, b"keep").unwrap();
    let route = format!("/api/project/{id}");
    status(
        s.raw(Method::DELETE, &route)
            .bearer_auth("bear")
            .header("X-LiNEBREAK-Harness", "other"),
        404,
    )
    .await;
    let mut feed = Feed::connect(&s).await;
    status(s.req(Method::DELETE, &route), 204).await;
    assert_eq!(json_body(s.get("/api/session/ses_child")).await, session);
    status(s.req(Method::DELETE, &route), 404).await;
    assert!(survivor.is_file());
    let frame: Value =
        serde_json::from_str(feed.frame().await.strip_prefix("data: ").unwrap()).unwrap();
    assert_eq!(
        frame,
        json!({"type":"project.deleted","data":{"harnessID":"mock","id":id}})
    );
    drop(s);
    let s = f.start(true);
    assert!(
        json_body(s.get("/api/project"))
            .await
            .as_array()
            .unwrap()
            .iter()
            .all(|p| p["canonical"] != cwd)
    );
    assert_eq!(json_body(s.get("/api/session/ses_child")).await, session);
    let recreated = json_body(s.create("ses_reopened", &cwd)).await;
    assert_eq!(recreated["data"]["projectID"], id);
    assert!(
        json_body(s.get("/api/project"))
            .await
            .as_array()
            .unwrap()
            .iter()
            .any(|p| p["canonical"] == cwd)
    );
}

#[tokio::test]
async fn project_folder_deletion_removes_children_but_rejects_protected_or_replaced_paths() {
    let f = Fixture::new();
    f.write(AUTH, &format!("{MOCK}{OTHER}"), "http://desk.test");
    let s = f.start(true);
    let roots = json_body(s.get("/api/project")).await;
    let root_id = roots[0]["id"].as_str().unwrap();
    assert_eq!(roots[0]["deletableFolder"], false);
    let guard: Value = status(
        s.req(
            Method::DELETE,
            &format!("/api/project/{root_id}?deleteFolder=true"),
        ),
        400,
    )
    .await
    .json()
    .await
    .unwrap();
    assert_eq!(guard["_tag"], "ProtectedProjectDirectory");
    assert!(guard["message"].is_string());
    assert_eq!(json_body(s.get("/api/project")).await, roots);
    let project: Value = create(&s, &f.root(), "to-remove", 201)
        .await
        .json()
        .await
        .unwrap();
    let id = project["data"]["id"].as_str().unwrap();
    let dir = format!("{}/to-remove", f.root());
    let route = format!("/api/project/{id}?deleteFolder=true&deleteSessions=true");
    json_body(s.create("ses_selected", &dir)).await;
    let nested: Value = create(&s, &dir, "nested", 201).await.json().await.unwrap();
    let nested = nested["data"]["canonical"].as_str().unwrap();
    json_body(s.create("ses_nested", nested)).await;
    fs::write(Path::new(nested).join("payload"), b"fixture").unwrap();
    let outside = f.dir.path().join("outside");
    fs::create_dir(&outside).unwrap();
    fs::write(outside.join("keep"), b"fixture").unwrap();
    symlink(&outside, Path::new(nested).join("outside")).unwrap();
    f.db()
        .execute(
            "INSERT INTO projects VALUES('proj_orphan','other',?)",
            [&dir],
        )
        .unwrap();
    status(s.req(Method::DELETE, &route), 204).await;
    assert!(!Path::new(&dir).exists());
    assert!(outside.join("keep").is_file());
    assert_eq!(json_body(s.get("/api/project")).await, roots);
    status(s.get("/api/session/ses_selected"), 404).await;
    let retained = f
        .db()
        .query_row("SELECT id FROM sessions WHERE id='ses_nested'", [], |r| {
            r.get::<_, String>(0)
        })
        .unwrap();
    assert_eq!(retained, "ses_nested");
    assert!(
        f.db()
            .query_row(
                "SELECT EXISTS(SELECT 1 FROM deleted_project_sessions WHERE id='ses_selected')",
                [],
                |r| r.get::<_, bool>(0)
            )
            .unwrap()
    );
    assert_eq!(
        f.db()
            .query_row(
                "SELECT count(*) FROM projects WHERE id='proj_orphan'",
                [],
                |r| r.get::<_, i64>(0)
            )
            .unwrap(),
        0
    );
    let protected: Value = create(&s, &f.root(), "replaced", 201)
        .await
        .json()
        .await
        .unwrap();
    let id = protected["data"]["id"].as_str().unwrap();
    let path = Path::new(&f.root()).join("replaced");
    fs::remove_dir(&path).unwrap();
    symlink(&outside, &path).unwrap();
    status(
        s.req(
            Method::DELETE,
            &format!("/api/project/{id}?deleteFolder=true"),
        ),
        403,
    )
    .await;
    assert!(outside.join("keep").is_file());
    assert_eq!(
        f.db()
            .query_row("SELECT count(*) FROM projects WHERE id=?", [id], |r| r
                .get::<_, i64>(0))
            .unwrap(),
        1
    );
}

#[tokio::test]
async fn disk_only_deletion_preserves_sessions_even_when_their_directory_is_removed() {
    let f = Fixture::new();
    f.write(AUTH, &format!("{MOCK}{OTHER}"), "http://desk.test");
    let s = f.start(true);
    let project: Value = create(&s, &f.root(), "disk-only", 201)
        .await
        .json()
        .await
        .unwrap();
    let id = project["data"]["id"].as_str().unwrap();
    let cwd = format!("{}/disk-only", f.root());
    let session = json_body(s.create("ses_keep", &cwd)).await;
    assert_eq!(session["data"]["projectID"], id);
    f.db()
        .execute(
            "INSERT INTO projects VALUES('proj_foreign','other',?)",
            [&cwd],
        )
        .unwrap();
    let route = format!("/api/project/{id}?deleteFolder=true&deleteSessions=false");
    let mut feed = Feed::connect(&s).await;
    status(s.req(Method::DELETE, &route), 204).await;
    assert!(!Path::new(&cwd).exists());
    let frame: Value =
        serde_json::from_str(feed.frame().await.strip_prefix("data: ").unwrap()).unwrap();
    assert_eq!(frame["type"], "project.deleted");
    let db = f.db();
    let retained = db
        .query_row(
            "SELECT project_id FROM sessions WHERE id='ses_keep'",
            [],
            |r| r.get::<_, String>(0),
        )
        .unwrap();
    assert_eq!(retained, id);
    assert!(
        db.query_row(
            "SELECT EXISTS(SELECT 1 FROM projects WHERE id='proj_foreign')",
            [],
            |r| r.get::<_, bool>(0)
        )
        .unwrap()
    );
    assert!(
        !db.query_row(
            "SELECT EXISTS(SELECT 1 FROM deleted_project_sessions WHERE id='ses_keep')",
            [],
            |r| r.get::<_, bool>(0)
        )
        .unwrap()
    );
}
