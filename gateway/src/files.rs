use crate::{config::Entry, http::Scope, sessions::Output, store::*};
use axum::{
    Extension, Json, Router,
    body::Body,
    extract::{Path as Param, Query, State},
    http::{HeaderMap, StatusCode, header},
    response::{IntoResponse, Response},
    routing::{get, post},
};
use base64::{Engine, engine::general_purpose::STANDARD};
use rusqlite::{OptionalExtension, params};
use rustix::fs::{CWD, Mode, OFlags, ResolveFlags, openat2};
use serde::Deserialize;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use std::{
    collections::HashSet,
    fs::{self, File},
    io::Seek,
    os::{
        fd::AsRawFd,
        unix::fs::{DirBuilderExt, MetadataExt},
    },
    path::{Component, Path, PathBuf},
    time::SystemTime,
};
use tokio::io::{AsyncReadExt, AsyncWriteExt};

pub(crate) const DENIED: Fault = Fault(StatusCode::FORBIDDEN, "Forbidden");
const TEMP_ROOT: &str = "/tmp";
const UPLOAD: &str = "/tmp/linebreak/uploads";
#[derive(Deserialize)]
struct Args {
    path: Option<String>,
    #[serde(rename = "location[directory]")]
    directory: Option<String>,
    query: Option<String>,
    limit: Option<usize>,
    #[serde(rename = "type")]
    kind: Option<String>,
}
pub(crate) fn fs_error(err: std::io::Error) -> Fault {
    match err.kind() {
        std::io::ErrorKind::NotFound | std::io::ErrorKind::NotADirectory => LOCATION,
        std::io::ErrorKind::PermissionDenied => DENIED,
        _ => INTERNAL,
    }
}
pub(crate) fn pinned(path: &Path, flags: OFlags) -> Api<File> {
    openat2(
        CWD,
        path,
        flags
            | OFlags::CLOEXEC
            | if flags.contains(OFlags::PATH) {
                OFlags::empty()
            } else {
                OFlags::NONBLOCK
            },
        Mode::empty(),
        ResolveFlags::NO_SYMLINKS,
    )
    .map(File::from)
    .map_err(|e| {
        if e == rustix::io::Errno::LOOP {
            DENIED
        } else {
            fs_error(e.into())
        }
    })
}
pub(crate) fn authorized(e: &Entry, path: &Path) -> Api<PathBuf> {
    let p = path.canonicalize().map_err(fs_error)?;
    if p.starts_with(UPLOAD) || !e.roots.iter().any(|r| p.starts_with(r)) {
        return Err(DENIED);
    }
    Ok(p)
}
pub(crate) fn workspace_file(e: &Entry, path: &Path) -> Api<File> {
    let file = pinned(&authorized(e, path)?, OFlags::RDONLY)?;
    if !file.metadata().map_err(fs_error)?.is_file() {
        return Err(LOCATION);
    }
    Ok(file)
}
fn dir(e: &Entry, q: &Args) -> Api<PathBuf> {
    match q.directory.as_deref() {
        Some(raw) => e.directory(raw).ok_or(LOCATION),
        None => e.roots.first().cloned().ok_or(LOCATION),
    }
}
pub(crate) fn fdpath(f: &File) -> PathBuf {
    format!("/proc/self/fd/{}", f.as_raw_fd()).into()
}
pub(crate) fn entries(e: &Entry, base: &Path) -> Api<Vec<(String, PathBuf, bool)>> {
    let f = pinned(&authorized(e, base)?, OFlags::RDONLY | OFlags::DIRECTORY)?;
    let mut list = vec![];
    for ent in fs::read_dir(fdpath(&f)).map_err(fs_error)? {
        let name = ent.map_err(fs_error)?.file_name();
        let Some(name) = name.to_str() else { continue };
        if let Ok(p) = authorized(e, &base.join(name))
            && let Ok(f) = pinned(&p, OFlags::PATH)
        {
            let m = f.metadata().map_err(fs_error)?;
            if m.is_file() || m.is_dir() {
                list.push((name.to_owned(), p, m.is_dir()));
            }
        }
    }
    list.sort_by(|a, b| a.0.cmp(&b.0));
    Ok(list)
}
async fn list(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Query(q): Query<Args>,
) -> Output {
    let e = g.entry(&scope).await?;
    tokio::task::spawn_blocking(move || {
        let base = authorized(&e, &dir(&e, &q)?.join(q.path.as_deref().unwrap_or("")))?;
        let data = entries(&e, &base)?
            .into_iter()
            .map(|(name, _, d)| json!({"path":name,"type":if d{"directory"}else{"file"}}))
            .collect::<Vec<_>>();
        Ok(Json(json!({"location":{"directory":base},"data":data})))
    })
    .await
    .map_err(|_| INTERNAL)?
}
async fn find(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Query(q): Query<Args>,
) -> Output {
    let e = g.entry(&scope).await?;
    tokio::task::spawn_blocking(move || {
        if q.kind.as_deref().is_some_and(|s| s != "file") {
            return Err(BAD);
        }
        let base = dir(&e, &q)?;
        let needle = q.query.unwrap_or_default().to_lowercase();
        let mut stack = vec![(base, PathBuf::new())];
        let mut visited = HashSet::new();
        let mut data = vec![];
        while let Some((path, rel)) = stack.pop() {
            if !visited.insert(path.clone()) {
                continue;
            }
            for (name, target, is_dir) in entries(&e, &path)? {
                let rel = rel.join(name);
                if is_dir {
                    stack.push((target, rel));
                } else if rel.to_string_lossy().to_lowercase().contains(&needle) {
                    data.push(rel);
                }
            }
        }
        data.sort();
        if let Some(limit) = q.limit {
            data.truncate(limit);
        }
        Ok(Json(json!({"data":data})))
    })
    .await
    .map_err(|_| INTERNAL)?
}
fn range(s: &str, len: u64) -> Option<(u64, u64)> {
    let (a, b) = s.strip_prefix("bytes=")?.split_once('-')?;
    if len == 0 {
        return None;
    }
    if a.is_empty() {
        let n = b.parse::<u64>().ok()?;
        return (n > 0).then(|| (len.saturating_sub(n), len - 1));
    }
    let start = a.parse::<u64>().ok()?;
    let end = if b.is_empty() {
        len - 1
    } else {
        b.parse::<u64>().ok()?.min(len - 1)
    };
    (start <= end).then_some((start, end))
}
fn serve(mut f: File, path: &Path, h: &HeaderMap) -> Api<Response> {
    let m = f.metadata().map_err(fs_error)?;
    if !m.is_file() {
        return Err(MISSING);
    }
    let time = m.modified().map_err(fs_error)?;
    let modified = httpdate::fmt_http_date(time);
    let len = m.len();
    let etag = format!(
        "\"{:x}-{:x}-{:x}-{:x}-{:x}\"",
        m.dev(),
        m.ino(),
        len,
        m.ctime(),
        m.ctime_nsec()
    );
    let mut r = Response::builder()
        .header(header::ETAG, &etag)
        .header(header::LAST_MODIFIED, &modified)
        .header(header::ACCEPT_RANGES, "bytes")
        .header(
            header::CONTENT_TYPE,
            mime_guess::from_path(path).first_or_octet_stream().as_ref(),
        );
    let unchanged = if let Some(tags) = h.get(header::IF_NONE_MATCH) {
        tags.to_str().is_ok_and(|s| {
            s.split(',')
                .map(str::trim)
                .any(|s| s == "*" || s.trim_start_matches("W/") == etag)
        })
    } else {
        h.get(header::IF_MODIFIED_SINCE)
            .and_then(|v| httpdate::parse_http_date(v.to_str().ok()?).ok())
            .is_some_and(|t| {
                t >= httpdate::parse_http_date(&modified).unwrap_or(SystemTime::UNIX_EPOCH)
            })
    };
    if unchanged {
        return r.status(304).body(Body::empty()).map_err(|_| INTERNAL);
    }
    let mut count = len;
    if let Some(raw) = h.get(header::RANGE) {
        let Some((a, b)) = raw.to_str().ok().and_then(|s| range(s, len)) else {
            return r
                .status(416)
                .header(header::CONTENT_RANGE, format!("bytes */{len}"))
                .body(Body::empty())
                .map_err(|_| INTERNAL);
        };
        count = b - a + 1;
        f.seek(std::io::SeekFrom::Start(a)).map_err(fs_error)?;
        r = r
            .status(206)
            .header(header::CONTENT_RANGE, format!("bytes {a}-{b}/{len}"));
    }
    let stream = tokio_util::io::ReaderStream::new(tokio::fs::File::from_std(f).take(count));
    r.header(header::CONTENT_LENGTH, count)
        .body(Body::from_stream(stream))
        .map_err(|_| INTERNAL)
}
async fn read(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Param(rel): Param<String>,
    Query(q): Query<Args>,
    h: HeaderMap,
) -> Api<Response> {
    if Path::new(&rel).is_absolute() {
        return Err(DENIED);
    }
    g.run(move |c| {
        let e = c.scope(scope.0.as_deref())?;
        let (file, path) = match dir_or_upload(&e, &q) {
            Ok(directory) => {
                let path = attachment_path(&c.db, &e, upload_root(c), &directory.join(rel))?;
                (pinned(&path, OFlags::RDONLY)?, path)
            }
            Err(error) => {
                let location = q
                    .directory
                    .as_deref()
                    .map(Path::new)
                    .filter(|p| !e.roots.is_empty() && p.starts_with(TEMP_ROOT))
                    .ok_or(error)?;
                let path = location.join(rel);
                (temporary_artifact(c, &path)?, path)
            }
        };
        serve(file, &path, &h)
    })
    .await
}

fn temporary_artifact(c: &Core, path: &Path) -> Api<File> {
    let relative = path.strip_prefix(TEMP_ROOT).map_err(|_| DENIED)?;
    if relative
        .components()
        .any(|part| !matches!(part, Component::Normal(_)))
        || is_upload(path)
    {
        return Err(DENIED);
    }
    let config = c.config_path();
    let data = c.config().data_dir(config).map_err(|_| INTERNAL)?;
    if [config, data.as_path(), upload_root(c)].iter().any(|root| {
        path.starts_with(root) || root.canonicalize().is_ok_and(|root| path.starts_with(root))
    }) {
        return Err(DENIED);
    }
    // Validate the same inode the response will stream. A path in /tmp may name
    // another account's file, a link to a file elsewhere, or a special file.
    let file = pinned(path, OFlags::PATH)?;
    let meta = file.metadata().map_err(fs_error)?;
    if !meta.is_file() || meta.uid() != rustix::process::geteuid().as_raw() || meta.nlink() != 1 {
        return Err(DENIED);
    }
    File::open(fdpath(&file)).map_err(fs_error)
}

fn dir_or_upload(e: &Entry, q: &Args) -> Api<PathBuf> {
    if let Some(location) = q
        .directory
        .as_deref()
        .filter(|d| Path::new(d).starts_with(UPLOAD))
    {
        return Ok(PathBuf::from(location));
    }
    dir(e, q)
}
pub(crate) fn attachment_path(
    db: &rusqlite::Connection,
    e: &Entry,
    root: &Path,
    path: &Path,
) -> Api<PathBuf> {
    if !path.starts_with(UPLOAD) {
        return authorized(e, path);
    }
    let relative = upload_relative(path)?;
    let owner: String = db
        .query_row(
            "SELECT harness FROM uploads WHERE path=?",
            [path.to_str()],
            |r| r.get(0),
        )
        .optional()?
        .ok_or(LOCATION)?;
    if owner != e.id {
        return Err(DENIED);
    }
    Ok(root.join(relative))
}
pub(crate) fn is_upload(path: &Path) -> bool {
    path.starts_with(UPLOAD)
}
pub(crate) fn upload_root(c: &Core) -> &Path {
    c.config()
        .server
        .upload_dir
        .as_deref()
        .unwrap_or_else(|| Path::new(UPLOAD))
}
fn upload_relative(path: &Path) -> Api<PathBuf> {
    let mut relative = PathBuf::new();
    for component in path.strip_prefix(UPLOAD).map_err(|_| DENIED)?.components() {
        match component {
            std::path::Component::Normal(part) => relative.push(part),
            _ => return Err(DENIED),
        }
    }
    if relative.as_os_str().is_empty()
        || Path::new(UPLOAD).join(&relative).as_os_str() != path.as_os_str()
    {
        return Err(BAD);
    }
    Ok(relative)
}
fn private_dir(path: &Path) -> Api<()> {
    match fs::DirBuilder::new().mode(0o700).create(path) {
        Ok(()) => (),
        Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => (),
        Err(e) => return Err(fs_error(e)),
    }
    let f = pinned(path, OFlags::DIRECTORY | OFlags::RDONLY)?;
    let m = f.metadata().map_err(fs_error)?;
    if m.uid() != rustix::process::geteuid().as_raw() || m.mode() & 0o022 != 0 {
        return Err(DENIED);
    }
    Ok(())
}
async fn write(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Query(q): Query<Args>,
    h: HeaderMap,
    body: Body,
) -> Output {
    if h.get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.split(';').next())
        != Some("application/octet-stream")
    {
        return Err(Fault(
            StatusCode::UNSUPPORTED_MEDIA_TYPE,
            "UnsupportedMediaType",
        ));
    }
    let (parent, name, path, upload, e) = g
        .run(move |c| {
            let e = c.scope(scope.0.as_deref())?;
            if q.directory.is_some() {
                dir(&e, &q)?;
            }
            let path = PathBuf::from(q.path.as_deref().ok_or(BAD)?);
            if !path.is_absolute() {
                return Err(BAD);
            }
            let upload = path.starts_with(UPLOAD);
            let target = if upload {
                let relative = upload_relative(&path)?;
                let root = upload_root(c);
                private_dir(root.parent().ok_or(BAD)?)?;
                private_dir(root)?;
                let mut dir = root.to_owned();
                for part in relative.parent().ok_or(BAD)?.components() {
                    dir.push(part);
                    private_dir(&dir)?;
                }
                let file = relative.file_name().ok_or(BAD)?;
                let owner =
                    c.db.query_row(
                        "SELECT harness FROM uploads WHERE path=?",
                        [path.to_str()],
                        |r| r.get::<_, String>(0),
                    )
                    .optional()?;
                if owner.as_ref().is_some_and(|h| h != &e.id)
                    || owner.is_none() && dir.join(file).symlink_metadata().is_ok()
                {
                    return Err(DENIED);
                }
                c.db.execute(
                    "INSERT OR IGNORE INTO uploads VALUES(?,?)",
                    params![path.to_str(), e.id],
                )?;
                dir.join(file)
            } else if path.symlink_metadata().is_ok() {
                authorized(&e, &path)?
            } else {
                authorized(&e, path.parent().ok_or(BAD)?)?.join(path.file_name().ok_or(BAD)?)
            };
            let parent = pinned(
                target.parent().ok_or(BAD)?,
                OFlags::RDONLY | OFlags::DIRECTORY,
            )?;
            Ok((
                parent,
                target.file_name().ok_or(BAD)?.to_owned(),
                path,
                upload,
                e,
            ))
        })
        .await?;
    let tmp = tempfile::NamedTempFile::new_in(fdpath(&parent)).map_err(fs_error)?;
    let mut writer = tokio::fs::File::from_std(tmp.reopen().map_err(fs_error)?);
    let mut input = tokio_util::io::StreamReader::new(futures_util::TryStreamExt::map_err(
        body.into_data_stream(),
        std::io::Error::other,
    ));
    tokio::io::copy(&mut input, &mut writer)
        .await
        .map_err(fs_error)?;
    writer.flush().await.map_err(fs_error)?;
    g.run(move |c| {
        let current = c.scope(Some(&e.id))?;
        let location = fs::read_link(fdpath(&parent)).map_err(fs_error)?;
        if !upload {
            authorized(&current, &location)?;
        }
        tmp.persist(fdpath(&parent).join(name))
            .map_err(|err| fs_error(err.error))?;
        Ok(Json(json!({"data":{"path":path}})))
    })
    .await
}
pub(crate) fn media_hash(bytes: &[u8]) -> String {
    format!("{:x}", Sha256::digest(bytes))
}
pub(crate) fn store_media(
    tx: &rusqlite::Transaction,
    h: &str,
    hash: &str,
    mime: &str,
    bytes: &[u8],
) -> Api<()> {
    tx.execute(
        "INSERT OR IGNORE INTO media VALUES(?,?,?,?)",
        params![h, hash, mime, bytes],
    )?;
    Ok(())
}
pub(crate) fn recover_user_media(tx: &rusqlite::Transaction) -> Api<()> {
    let mut stmt = tx.prepare(
        "SELECT m.seq,s.harness_id,m.body FROM messages m JOIN sessions s ON s.id=m.session_id
         WHERE json_extract(m.body,'$.type')='user'
           AND EXISTS(SELECT 1 FROM json_each(m.body,'$.files') WHERE CASE WHEN type='object' THEN json_extract(value,'$.uri') END LIKE 'data:image/%')",
    )?;
    let mut rows = stmt.query([])?;
    while let Some(row) = rows.next()? {
        let seq: i64 = row.get(0)?;
        let harness: String = row.get(1)?;
        let mut message: Value = serde_json::from_str(&row.get::<_, String>(2)?)?;
        let Some(files) = message["files"].as_array_mut() else {
            continue;
        };
        let mut changed = false;
        for file in files.iter_mut() {
            if let Some((mime, data)) = file["uri"]
                .as_str()
                .and_then(|uri| uri.strip_prefix("data:"))
                .and_then(|uri| uri.split_once(";base64,"))
                && mime.starts_with("image/")
                && header::HeaderValue::from_str(mime).is_ok()
                && let Ok(bytes) = STANDARD.decode(data)
            {
                let mime = mime.to_owned();
                let hash = media_hash(&bytes);
                store_media(tx, &harness, &hash, &mime, &bytes)?;
                file["uri"] = json!(format!("media:{hash}"));
                file["mime"] = json!(mime);
                file["bytes"] = json!(bytes.len());
                changed = true;
            }
        }
        if changed {
            tx.execute(
                "UPDATE messages SET body=? WHERE seq=?",
                params![message.to_string(), seq],
            )?;
        }
    }
    Ok(())
}
pub(crate) fn capture_update(tx: &rusqlite::Transaction, h: &str, update: &mut Value) -> Api<()> {
    if let Some(content) = update.get_mut("content") {
        if let Some(items) = content.as_array_mut() {
            for item in items {
                if let Some(block) = item.get_mut("content") {
                    capture(tx, h, block)?;
                }
            }
        } else {
            capture(tx, h, content)?;
        }
    }
    Ok(())
}
pub fn capture(tx: &rusqlite::Transaction, h: &str, block: &mut Value) -> Api<()> {
    if !matches!(block["type"].as_str(), Some("image" | "audio")) {
        return Ok(());
    }
    if let (Some(data), Some(mime)) = (block["data"].as_str(), block["mimeType"].as_str())
        && let Ok(bytes) = STANDARD.decode(data)
    {
        let hash = media_hash(&bytes);
        store_media(tx, h, &hash, mime, &bytes)?;
        *block = json!({"type":"resource_link","uri":format!("media:{hash}"),"mimeType":mime,"size":bytes.len()});
    }
    Ok(())
}
async fn media(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Param(hash): Param<String>,
) -> Api<Response> {
    g.run(move |c| {
        let e = c.scope(scope.0.as_deref())?;
        if hash.len() != 64
            || !hash
                .bytes()
                .all(|b| b.is_ascii_digit() || matches!(b, b'a'..=b'f'))
        {
            return Err(MISSING);
        }
        let (mime, bytes) =
            c.db.query_row(
                "SELECT mime,bytes FROM media WHERE harness=? AND hash=?",
                params![e.id, hash],
                |r| Ok((r.get::<_, String>(0)?, r.get::<_, Vec<u8>>(1)?)),
            )
            .optional()?
            .ok_or(MISSING)?;
        Ok(([(header::CONTENT_TYPE, mime)], bytes).into_response())
    })
    .await
}
pub fn routes() -> Router<Gateway> {
    Router::new()
        .route("/api/fs/list", get(list))
        .route("/api/fs/find", get(find))
        .route("/api/fs/read/{*path}", get(read))
        .route("/api/experimental/fs/write", post(write))
        .route("/api/experimental/media/{hash}", get(media))
}
