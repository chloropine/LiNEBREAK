use crate::{config::Entry, files, http::Scope, sessions::Output, store::*};
use axum::{
    Extension, Json, Router,
    extract::{Path as Param, Query, State, rejection::JsonRejection},
    http::StatusCode,
    routing::{delete, get},
};
use rusqlite::{Connection, OptionalExtension, Transaction, params};
use rustix::fs::OFlags;
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    fs::{self, File},
    io::ErrorKind,
    path::{Path, PathBuf},
};

pub const PROTECTED: Fault = Fault(StatusCode::BAD_REQUEST, "ProtectedProjectDirectory");
pub const OUTSIDE: Fault = Fault(StatusCode::FORBIDDEN, "ProjectDirectoryForbidden");

pub fn routes() -> Router<Gateway> {
    Router::new()
        .route("/api/project", get(list).post(create))
        .route("/api/project/{projectID}", delete(remove))
}

fn wire(id: &str, directory: &Path, deletable_folder: bool) -> Value {
    json!({
        "id": id,
        "canonical": directory,
        "name": directory.file_name().and_then(|n| n.to_str()),
        "deletableFolder": deletable_folder,
    })
}
fn frame(kind: &str, h: &str, mut data: Value) -> Value {
    data["harnessID"] = json!(h);
    json!({"type":kind,"data":data})
}

pub fn suppressed(db: &Connection, h: &str, directory: &str) -> Api<bool> {
    Ok(db.query_row(
        "SELECT EXISTS(SELECT 1 FROM project_tombstones WHERE harness_id=? AND directory=?)",
        params![h, directory],
        |r| r.get(0),
    )?)
}
pub fn register(tx: &Transaction, h: &str, directory: &str) -> Api<String> {
    tx.execute(
        "DELETE FROM project_tombstones WHERE harness_id=? AND directory=?",
        params![h, directory],
    )?;
    tx.execute(
        "INSERT INTO projects VALUES(?,?,?) ON CONFLICT(harness_id,directory) DO NOTHING",
        params![id("proj"), h, directory],
    )?;
    Ok(tx.query_row(
        "SELECT id FROM projects WHERE harness_id=? AND directory=?",
        params![h, directory],
        |r| r.get(0),
    )?)
}
pub fn for_mock_session(tx: &Transaction, e: &Entry, dir: &Path) -> Api<String> {
    let cwd = dir.to_str().ok_or(LOCATION)?;
    if suppressed(tx, &e.id, cwd)? {
        return register(tx, &e.id, cwd);
    }
    let mut stmt = tx.prepare(
        "SELECT p.id,p.directory FROM projects p WHERE p.harness_id=?
         AND NOT EXISTS (SELECT 1 FROM project_tombstones t WHERE t.harness_id=p.harness_id AND t.directory=p.directory)
         ORDER BY length(p.directory) DESC",
    )?;
    let mut rows = stmt.query([&e.id])?;
    while let Some(row) = rows.next()? {
        if dir.starts_with(row.get::<_, String>(1)?) {
            return Ok(row.get(0)?);
        }
    }
    let root = e
        .roots
        .iter()
        .filter(|root| dir.starts_with(root))
        .max_by_key(|root| root.components().count())
        .ok_or(LOCATION)?;
    register(tx, &e.id, root.to_str().ok_or(LOCATION)?)
}

async fn list(State(g): State<Gateway>, Extension(scope): Extension<Scope>) -> Output {
    g.run(move |c| {
        let e = c.scope(scope.0.as_deref())?;
        let mut stmt = c.db.prepare(
            "SELECT p.id,p.directory FROM projects p WHERE p.harness_id=?
             AND p.id NOT IN (SELECT id FROM deleting_projects)
             AND NOT EXISTS (SELECT 1 FROM project_tombstones t WHERE t.harness_id=p.harness_id AND t.directory=p.directory)
             ORDER BY p.directory",
        )?;
        let mut rows = stmt.query([&e.id])?;
        let mut data = vec![];
        let (home, canonical_home) = home_paths();
        while let Some(row) = rows.next()? {
            let raw: String = row.get(1)?;
            if let Some(directory) = e.directory(&raw) {
                let deletable = Path::new(&raw) == directory
                    && e.roots
                        .iter()
                        .any(|root| directory != *root && directory.starts_with(root))
                    && !protected_folder_with(
                        c,
                        &directory,
                        home.as_deref(),
                        canonical_home.as_deref(),
                    );
                data.push(wire(&row.get::<_, String>(0)?, &directory, deletable));
            }
        }
        Ok(Json(json!(data)))
    }).await
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Create {
    parent_directory: String,
    name: String,
}

// Keep the kernel operations relative to a pinned, no-symlinks parent directory.
struct DirectoryEntry {
    path: PathBuf,
    parent: File,
}
impl DirectoryEntry {
    fn new(path: PathBuf) -> Api<Self> {
        let parent = files::pinned(
            path.parent().ok_or(PROTECTED)?,
            OFlags::PATH | OFlags::DIRECTORY,
        )?;
        Ok(Self { path, parent })
    }
    fn relative(&self) -> Api<PathBuf> {
        let parent = files::fdpath(&self.parent);
        if fs::read_link(&parent).map_err(files::fs_error)?
            != self.path.parent().ok_or(PROTECTED)?
        {
            return Err(OUTSIDE);
        }
        Ok(parent.join(self.path.file_name().ok_or(PROTECTED)?))
    }
}

async fn create(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    body: Result<Json<Create>, JsonRejection>,
) -> Api<(StatusCode, Json<Value>)> {
    let Json(input) = body.map_err(|_| BAD)?;
    tokio::spawn(create_project(g, scope, input))
        .await
        .map_err(|_| INTERNAL)?
}
async fn create_project(g: Gateway, scope: Scope, input: Create) -> Api<(StatusCode, Json<Value>)> {
    let name = input.name.trim();
    if name.is_empty()
        || matches!(name, "." | "..")
        || name.contains(['/', '\\'])
        || input.name.chars().any(char::is_control)
    {
        return Err(BAD);
    }
    let name = name.to_owned();
    let _guard = g.project_gate.lock().await;
    let (e, target) = g
        .run(move |c| {
            let e = c.scope(scope.0.as_deref())?;
            let parent = Path::new(&input.parent_directory);
            if !parent.is_absolute() {
                return Err(OUTSIDE);
            }
            let parent = files::authorized(&e, parent)?;
            let target = DirectoryEntry::new(parent.join(name))?;
            Ok((e, target))
        })
        .await?;
    let relative = target.relative()?;
    tokio::fs::create_dir(&relative).await.map_err(|e| {
        if e.kind() == ErrorKind::AlreadyExists {
            CONFLICT
        } else {
            files::fs_error(e)
        }
    })?;
    let path = target.path.clone();
    let result = g
        .run(move |c| {
            let directory = path.to_str().ok_or(BAD)?;
            if e.directory(directory).as_deref() != Some(&path) {
                return Err(OUTSIDE);
            }
            let deletable = deletable_folder(c, &e, &path);
            c.commit(|tx, events| {
                let id = register(tx, &e.id, directory)?;
                let project = wire(&id, &path, deletable);
                events.push(frame("project.updated", &e.id, project.clone()));
                Ok((StatusCode::CREATED, Json(json!({"data":project}))))
            })
        })
        .await;
    if result.is_err()
        && let Ok(relative) = target.relative()
    {
        let _ = tokio::fs::remove_dir(relative).await;
    }
    result
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Delete {
    #[serde(default)]
    delete_folder: bool,
    #[serde(default)]
    delete_sessions: bool,
}
struct Session {
    id: String,
    native: Option<String>,
    active: bool,
}

fn home_paths() -> (Option<PathBuf>, Option<PathBuf>) {
    let home = std::env::var_os("HOME").map(PathBuf::from);
    let canonical_home = home.as_ref().and_then(|h| h.canonicalize().ok());
    (home, canonical_home)
}

fn protected_folder_with(
    c: &Core,
    path: &Path,
    home: Option<&Path>,
    canonical_home: Option<&Path>,
) -> bool {
    path == Path::new("/")
        || home
            .into_iter()
            .chain(canonical_home)
            .any(|h| h.starts_with(path))
        || c.entries()
            .iter()
            .flat_map(|e| &e.roots)
            .any(|root| root.starts_with(path))
}

fn protected_folder(c: &Core, path: &Path) -> bool {
    let (home, canonical_home) = home_paths();
    protected_folder_with(c, path, home.as_deref(), canonical_home.as_deref())
}

fn deletable_folder(c: &Core, e: &Entry, path: &Path) -> bool {
    path.is_dir()
        && e.roots
            .iter()
            .any(|root| path != root && path.starts_with(root))
        && !protected_folder(c, path)
}

fn folder(c: &Core, e: &Entry, path: &Path) -> Api<DirectoryEntry> {
    if protected_folder(c, path) {
        return Err(PROTECTED);
    }
    if !path.is_absolute() || !e.roots.iter().any(|root| path.starts_with(root)) {
        return Err(OUTSIDE);
    }
    // A missing basename is safe to retry only under its original, still authorized parent.
    let canonical = match path.canonicalize() {
        Ok(canonical) => canonical,
        Err(err)
            if err.kind() == ErrorKind::NotFound
                && path
                    .symlink_metadata()
                    .is_err_and(|e| e.kind() == ErrorKind::NotFound) =>
        {
            let parent = files::authorized(e, path.parent().ok_or(PROTECTED)?)?;
            parent.join(path.file_name().ok_or(PROTECTED)?)
        }
        Err(err) => return Err(files::fs_error(err)),
    };
    if canonical != path || canonical.is_file() {
        return Err(OUTSIDE);
    }
    DirectoryEntry::new(canonical)
}

fn prepare(
    c: &mut Core,
    e: &Entry,
    project_id: &str,
    input: &Delete,
) -> Api<(String, Option<DirectoryEntry>, Vec<Session>)> {
    let directory: String = c.db.query_row(
        "SELECT p.directory FROM projects p WHERE p.id=? AND p.harness_id=?
         AND NOT EXISTS (SELECT 1 FROM project_tombstones t WHERE t.harness_id=p.harness_id AND t.directory=p.directory)",
        params![project_id, e.id],
        |r| r.get(0),
    ).optional()?.ok_or(MISSING)?;
    let target = input
        .delete_folder
        .then(|| folder(c, e, Path::new(&directory)))
        .transpose()?;
    let sessions = if input.delete_sessions {
        c.commit(|tx, events| {
            tx.execute("INSERT INTO deleting_projects VALUES(?)", [project_id])?;
            let sessions = tx.prepare(
                "SELECT id,native,active IS NOT NULL FROM sessions WHERE harness_id=? AND project_id=? ORDER BY id",
            )?.query_map(params![e.id, project_id], |r| Ok(Session {
                id: r.get(0)?, native: r.get(1)?, active: r.get(2)?,
            }))?.collect::<rusqlite::Result<Vec<_>>>()?;
            for session in sessions.iter().filter(|s| s.active) {
                tx.execute(
                    "UPDATE sessions SET active=NULL,superseded=NULL,idle=max(updated+1,?1),updated=max(updated+1,?1) WHERE id=?2",
                    params![now(), session.id],
                )?;
                insert_message(tx, &session.id, &json!({"id":id("msg"),"type":"idle","outcome":"cancelled"}))?;
                events.push(event("session.execution.interrupted", &e.id, &session.id, json!({"reason":"project_deleted"})));
            }
            Ok(sessions)
        })?
    } else {
        Vec::new()
    };
    Ok((directory, target, sessions))
}

fn unregister(tx: &Transaction, events: &mut Vec<Value>, id: &str, h: &str, dir: &str) -> Api<()> {
    let registered = tx.execute(
        "INSERT OR IGNORE INTO project_tombstones VALUES(?,?)",
        params![h, dir],
    )? != 0;
    // Surviving sessions keep their project ID and its foreign-key backing row.
    tx.execute(
        "DELETE FROM projects WHERE id=? AND NOT EXISTS(SELECT 1 FROM sessions WHERE project_id=?)",
        params![id, id],
    )?;
    if registered {
        events.push(frame("project.deleted", h, json!({"id":id})));
    }
    Ok(())
}

fn finish(
    c: &mut Core,
    e: &Entry,
    id: &str,
    directory: &str,
    sessions: &[Session],
    folder: Option<&Path>,
) -> Api<()> {
    c.commit(|tx, events| {
        for session in sessions {
            tx.execute(
                "INSERT INTO deleted_project_sessions VALUES(?)",
                [&session.id],
            )?;
            crate::sessions::remove(tx, events, &e.id, &session.id)?;
        }
        unregister(tx, events, id, &e.id, directory)?;
        if let Some(folder) = folder {
            let orphaned = tx
                .prepare(
                    "SELECT id,harness_id,directory FROM projects p
                 WHERE p.id!=? AND NOT EXISTS(SELECT 1 FROM sessions s WHERE s.project_id=p.id)
                 ORDER BY id",
                )?
                .query_map([id], |r| {
                    Ok((
                        r.get::<_, String>(0)?,
                        r.get::<_, String>(1)?,
                        r.get::<_, String>(2)?,
                    ))
                })?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            for (id, h, dir) in orphaned {
                if Path::new(&dir).starts_with(folder) {
                    unregister(tx, events, &id, &h, &dir)?;
                }
            }
        }
        tx.execute("DELETE FROM deleting_projects WHERE id=?", [id])?;
        Ok(())
    })
}

async fn remove(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Param(id): Param<String>,
    Query(input): Query<Delete>,
) -> Api<StatusCode> {
    tokio::spawn(remove_project(g, scope, id, input))
        .await
        .map_err(|_| INTERNAL)?
}
async fn remove_project(g: Gateway, scope: Scope, id: String, input: Delete) -> Api<StatusCode> {
    let _guard = g.project_gate.lock().await;
    let e = g.entry(&scope).await?;
    let _host_guard = match &e.host {
        Some(h) => Some(h.gate.lock().await),
        None => None,
    };
    let probe_guard = match &e.host {
        Some(h) => Some(h.probe_lock.write().await),
        None => None,
    };
    let entry = e.clone();
    let project_id = id.clone();
    let delete_sessions = input.delete_sessions;
    let (directory, target, sessions) = g
        .run(move |c| prepare(c, &entry, &project_id, &input))
        .await?;
    let native = sessions
        .iter()
        .filter_map(|s| s.native.clone())
        .collect::<Vec<_>>();
    let keys = sessions
        .iter()
        .map(|s| (s.id.clone(), s.native.clone(), s.active))
        .collect::<Vec<_>>();
    let result = async {
        if !keys.is_empty() {
            crate::acp::stop_project_workers(&g, &e, keys.clone()).await?;
        }
        if let Some(folder) = &target
            && let Err(err) = tokio::fs::remove_dir_all(folder.relative()?).await
            && err.kind() != ErrorKind::NotFound
        {
            return Err(files::fs_error(err));
        }
        let entry = e.clone();
        let orphan_cleanup = target.filter(|_| delete_sessions).map(|f| f.path);
        let project_id = id.clone();
        g.run(move |c| {
            finish(
                c,
                &entry,
                &project_id,
                &directory,
                &sessions,
                orphan_cleanup.as_deref(),
            )
        })
        .await
    }
    .await;
    drop(probe_guard);
    if let Err(err) = result {
        g.run(move |c| {
            c.db.execute("DELETE FROM deleting_projects WHERE id=?", [&id])?;
            Ok(())
        })
        .await?;
        for (sid, _, _) in keys {
            crate::inbox::kick(g.clone(), sid);
        }
        return Err(err);
    }
    crate::acp::delete_native_sessions(&g, &e, native).await;
    Ok(StatusCode::NO_CONTENT)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn project_delete_flags_default_to_false_and_are_independent() {
        for (payload, folder, sessions) in [
            (json!({}), false, false),
            (json!({"deleteFolder":true}), true, false),
            (json!({"deleteSessions":true}), false, true),
            (
                json!({"deleteFolder":true,"deleteSessions":true}),
                true,
                true,
            ),
        ] {
            let input: Delete = serde_json::from_value(payload).unwrap();
            assert_eq!(
                (input.delete_folder, input.delete_sessions),
                (folder, sessions)
            );
        }
    }
}
