use crate::{
    config::{Config, default_config},
    files::{DENIED, fs_error, pinned},
    http::Principal,
    service,
    store::{Api, Core, Fault, Gateway, INTERNAL, MISSING},
    update::InProgressGuard,
};
use axum::{
    Extension, Json, Router,
    extract::{Request, State},
    http::{HeaderValue, StatusCode, header},
    middleware::{self, Next},
    response::Response,
    routing::get,
};
use rustix::fs::OFlags;
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use std::{
    fs,
    io::{Read, Write},
    os::unix::fs::MetadataExt,
    path::{Path, PathBuf},
};

const ACTIVE: Fault = Fault(StatusCode::CONFLICT, "ControlActiveSessions");
const CHANGED: Fault = Fault(StatusCode::CONFLICT, "ControlConfigChanged");
const INVALID: Fault = Fault(StatusCode::UNPROCESSABLE_ENTITY, "ControlInvalidConfig");
const RESTART_REQUIRED: Fault = Fault(StatusCode::PRECONDITION_FAILED, "ControlRestartRequired");
const UNMANAGED: Fault = Fault(StatusCode::NOT_IMPLEMENTED, "ControlUnmanagedService");
pub const TRANSITION: Fault = Fault(StatusCode::CONFLICT, "ControlInProgress");

async fn operator(
    Extension(principal): Extension<Principal>,
    request: Request,
    next: Next,
) -> Api<Response> {
    if std::env::var("LINEBREAK_REMOTE_CONTROL").as_deref() != Ok("1") {
        return Err(MISSING);
    }
    if principal.0 != "bearer" && !principal.0.starts_with("basic:") {
        return Err(DENIED);
    }
    let mut response = next.run(request).await;
    response
        .headers_mut()
        .insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    Ok(response)
}

async fn status() -> Json<Value> {
    Json(json!({"managedService": service::is_current_process_managed().await}))
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Snapshot {
    path: String,
    text: String,
    revision: String,
    restart_required: bool,
}

fn config_file(c: &Core) -> Api<(PathBuf, String)> {
    let path = c.config_path().canonicalize().map_err(fs_error)?;
    let mut file = pinned(&path, OFlags::RDONLY)?;
    if !file.metadata().map_err(fs_error)?.is_file() {
        return Err(DENIED);
    }
    let mut text = String::new();
    file.read_to_string(&mut text).map_err(fs_error)?;
    Ok((path, text))
}

fn snapshot(c: &Core, text: String, restart_required: bool) -> Snapshot {
    let path = c.config_path();
    Snapshot {
        path: if default_config().is_ok_and(|default| default == path) {
            "~/.linebreak/config.toml".into()
        } else {
            path.display().to_string()
        },
        revision: crate::files::media_hash(text.as_bytes()),
        text,
        restart_required,
    }
}

async fn read_config(State(g): State<Gateway>) -> Api<Json<Snapshot>> {
    g.run(|c| {
        let (_, text) = config_file(c)?;
        let restart_required = Config::parse(&text)
            .and_then(|cfg| c.requires_restart(&cfg))
            .unwrap_or(false);
        Ok(Json(snapshot(c, text, restart_required)))
    })
    .await
}

#[derive(Deserialize)]
struct Edit {
    text: String,
    revision: String,
}

fn replace_config(path: &Path, text: &str, previous: &str) -> Api<()> {
    let original = fs::metadata(path).map_err(fs_error)?;
    if original.uid() != rustix::process::geteuid().as_raw() {
        return Err(DENIED);
    }
    let mut staged =
        tempfile::NamedTempFile::new_in(path.parent().ok_or(INTERNAL)?).map_err(fs_error)?;
    staged.write_all(text.as_bytes()).map_err(fs_error)?;
    if staged.as_file().metadata().map_err(fs_error)?.gid() != original.gid() {
        rustix::fs::fchown(
            staged.as_file(),
            None,
            Some(rustix::process::Gid::from_raw(original.gid())),
        )
        .map_err(|error| fs_error(error.into()))?;
    }
    staged
        .as_file()
        .set_permissions(original.permissions())
        .map_err(fs_error)?;
    staged.as_file().sync_all().map_err(fs_error)?;
    if fs::read_to_string(path).map_err(fs_error)? != previous {
        return Err(CHANGED);
    }
    staged
        .persist(path)
        .map_err(|error| fs_error(error.error))?;
    Ok(())
}

async fn save_config(State(g): State<Gateway>, Json(edit): Json<Edit>) -> Api<Json<Snapshot>> {
    g.run(move |c| {
        c.require_service_ready()?;
        let (path, previous) = config_file(c)?;
        if crate::files::media_hash(previous.as_bytes()) != edit.revision {
            return Err(CHANGED);
        }
        let config = Config::parse(&edit.text).map_err(|_| INVALID)?;
        let restart_required = c.requires_restart(&config).map_err(|_| INVALID)?;
        c.validate_config(config).map_err(|_| INVALID)?;
        replace_config(&path, &edit.text, &previous)?;
        Ok(Json(snapshot(c, edit.text, restart_required)))
    })
    .await
}

#[derive(Deserialize)]
#[serde(rename_all = "snake_case")]
enum ServiceAction {
    Reload,
    Restart,
    Stop,
}

#[derive(Deserialize)]
struct ServiceRequest {
    action: ServiceAction,
}

fn require_idle(c: &Core) -> Api<()> {
    c.require_service_ready()?;
    if c.active_sessions()? > 0 {
        return Err(ACTIVE);
    }
    Ok(())
}

async fn perform(
    State(g): State<Gateway>,
    Json(request): Json<ServiceRequest>,
) -> Api<Json<Value>> {
    // Keep the reservation and systemd request together even when the phone disconnects.
    tokio::spawn(async move {
        let _operation = InProgressGuard::try_acquire(&g.update_in_progress).ok_or(TRANSITION)?;
        let _projects = g.project_gate.lock().await;
        if matches!(request.action, ServiceAction::Reload) {
            g.run(|c| {
                require_idle(c)?;
                let config = Config::load(c.config_path()).map_err(|_| INVALID)?;
                if c.requires_restart(&config).map_err(|_| INVALID)? {
                    return Err(RESTART_REQUIRED);
                }
                c.apply_config(config).map_err(|_| INVALID)
            })
            .await?;
            let gateway = g.clone();
            tokio::spawn(async move { crate::acp::probe_all(&gateway).await });
        } else {
            if !service::is_current_process_managed().await {
                return Err(UNMANAGED);
            }
            g.run(|c| {
                require_idle(c)?;
                c.service_transition = true;
                Ok(())
            })
            .await?;
            let result = match request.action {
                ServiceAction::Restart => service::restart_nonblocking().await,
                ServiceAction::Stop => service::stop_nonblocking().await,
                ServiceAction::Reload => unreachable!(),
            };
            if result.is_err() {
                g.run(|c| {
                    c.service_transition = false;
                    Ok(())
                })
                .await?;
                return Err(INTERNAL);
            }
            let gateway = g.clone();
            tokio::spawn(async move {
                service::wait_for_unit_job_to_clear().await;
                let _ = gateway
                    .run(|c| {
                        c.service_transition = false;
                        Ok(())
                    })
                    .await;
            });
        }
        Ok(Json(json!({"pid": std::process::id()})))
    })
    .await
    .map_err(|_| INTERNAL)?
}

pub fn routes() -> Router<Gateway> {
    Router::new()
        .route("/api/control", get(status).post(perform))
        .route("/api/control/config", get(read_config).put(save_config))
        .route_layer(middleware::from_fn(operator))
}
