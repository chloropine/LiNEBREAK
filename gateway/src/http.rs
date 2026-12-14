use crate::{
    config::identifier,
    mock,
    sessions::{self, Output},
    store::*,
};
use axum::{
    Extension, Json, Router,
    body::{Body, Bytes, HttpBody},
    extract::{Query, Request, State},
    http::{StatusCode, header},
    middleware::{self, Next},
    response::{IntoResponse, Response},
    routing::{any, get, post},
};
use futures_util::stream;

use serde::Deserialize;
use serde_json::{Value, json};
use std::{convert::Infallible, time::Duration};
use tokio::time::{Instant, MissedTickBehavior, interval_at};

#[derive(Clone)]
pub struct Principal(pub String);
#[derive(Clone)]
pub struct Scope(pub Option<String>);
async fn scope(mut req: Request, next: Next) -> Api<Response> {
    let mut headers = req.headers().get_all("x-linebreak-harness").iter();
    let value = headers
        .next()
        .map(|v| v.to_str().map_err(|_| BAD))
        .transpose()?;
    if headers.next().is_some() || value.is_some_and(|s| !identifier(s)) {
        return Err(BAD);
    }
    let scope = Scope(value.map(str::to_owned));
    req.extensions_mut().insert(scope);
    Ok(next.run(req).await)
}
async fn auth(State(g): State<Gateway>, mut req: Request, next: Next) -> Api<Response> {
    let mut headers = req.headers().get_all(header::AUTHORIZATION).iter();
    let value = headers
        .next()
        .and_then(|v| v.to_str().ok())
        .ok_or(UNAUTH)?
        .to_owned();
    if headers.next().is_some() {
        return Err(UNAUTH);
    }
    let principal = g.run(move |c| c.authenticate(&value)).await?;
    req.extensions_mut().insert(Principal(principal));
    // Correlation values are caller-controlled. Echo safe HTTP header values only
    // to the caller, never into application logs.
    let correlation = ["x-linebreak-op", "x-linebreak-req", "x-linebreak-attempt"]
        .map(|k| (k, req.headers().get(k).cloned()));
    let _media_uri = req
        .headers()
        .get_all("x-linebreak-capabilities")
        .iter()
        .filter_map(|v| v.to_str().ok())
        .flat_map(|s| s.split(','))
        .any(|s| s.trim() == "experimental-media-uri");
    let mut response = next.run(req).await;
    for (name, value) in correlation {
        if let Some(value) = value {
            response.headers_mut().insert(name, value);
        }
    }
    Ok(response)
}
pub fn router(g: Gateway) -> Router {
    let scoped = Router::new()
        .merge(crate::acp::bridge::routes())
        .merge(crate::files::routes())
        .merge(crate::inbox::routes())
        .merge(crate::push::scoped())
        .merge(crate::projects::routes())
        .route("/api/agent", get(agents))
        .route("/api/command", get(crate::acp::workspace::list))
        .route("/api/skill", get(crate::acp::workspace::list))
        .route("/api/mcp", get(crate::acp::workspace::list))
        .route("/api/integration", get(crate::acp::workspace::list))
        .route(
            "/api/experimental/mcp/{name}/connect",
            post(crate::acp::workspace::mcp_action),
        )
        .route(
            "/api/experimental/mcp/{name}/disconnect",
            post(crate::acp::workspace::mcp_action),
        )
        .route("/api/model", get(models))
        .route("/api/model/default", get(default_model))
        .route("/api/session", get(sessions::list).post(sessions::create))
        .route("/api/session/active", get(sessions::active))
        .route(
            "/api/session/{sid}",
            get(sessions::get)
                .patch(sessions::patch)
                .delete(sessions::delete),
        )
        .route("/api/session/{sid}/view", post(sessions::view))
        .route("/api/session/{sid}/message", get(sessions::messages))
        .route("/api/session/{sid}/message/{mid}", get(sessions::message))
        .route("/api/session/{sid}/prompt", post(mock::prompt))
        .route("/api/session/{sid}/agent", post(crate::acp::routes::select))
        .route("/api/session/{sid}/model", post(crate::acp::routes::select))
        .route(
            "/api/session/{sid}/command",
            post(crate::acp::routes::command),
        )
        .route(
            "/api/session/{sid}/interrupt",
            post(crate::acp::routes::interrupt),
        )
        .route(
            "/api/session/{sid}/move",
            post(crate::acp::routes::unsupported),
        )
        .route(
            "/api/session/{sid}/fork",
            post(crate::acp::routes::unsupported),
        )
        .route(
            "/api/session/{sid}/compact",
            post(crate::acp::routes::unsupported),
        )
        .route(
            "/api/session/{sid}/revert/stage",
            post(crate::acp::routes::unsupported),
        )
        .route(
            "/api/session/{sid}/background",
            post(crate::acp::routes::unsupported),
        )
        .route(
            "/api/session/{sid}/revert",
            axum::routing::delete(crate::acp::routes::unsupported),
        )
        .route_layer(middleware::from_fn(scope));
    let protected = scoped
        .merge(crate::push::routes())
        .merge(crate::update::routes())
        .merge(crate::control::routes())
        .route("/api/info", get(info))
        .route("/api/harnesses", get(harnesses))
        .route("/api/event", get(events))
        .fallback(|| async { StatusCode::NOT_FOUND })
        .layer(middleware::from_fn_with_state(g.clone(), auth))
        .with_state(g.clone());
    Router::new()
        .route("/auth/connect/{code}", get(redeem))
        .route("/openapi.json", any(excluded))
        .route("/api/experimental/voice/{*path}", any(excluded))
        .route("/api/experimental/client-mcp", any(excluded))
        .with_state(g)
        .fallback_service(protected)
}
async fn excluded() -> StatusCode {
    StatusCode::NOT_FOUND
}
async fn redeem(State(g): State<Gateway>, req: Request) -> Api<Response> {
    if req.method() != axum::http::Method::GET
        || req.uri().query().is_some()
        || !req.body().is_end_stream()
    {
        return Err(BAD);
    }
    let code = req
        .uri()
        .path()
        .strip_prefix("/auth/connect/")
        .ok_or(UNAUTH)?
        .to_owned();
    let val = g.run(move |c| c.redeem(&code)).await?;
    Ok(([(header::CACHE_CONTROL, "no-store")], Json(val)).into_response())
}
async fn info(State(g): State<Gateway>) -> Output {
    g.run(|c| {
        Ok(Json(json!({
            "version": env!("CARGO_PKG_VERSION"), "pid": std::process::id(),
            "urls": c.config().server.urls, "paths": {"tmp": "/tmp/linebreak"}
        })))
    })
    .await
}
async fn harnesses(State(g): State<Gateway>) -> Output {
    g.run(|c| {
        Ok(Json(
            json!({"data":c.entries().iter().map(|e|crate::acp::workspace::descriptor(&c.db,e)).collect::<Api<Vec<_>>>()?}),
        ))
    })
    .await
}
#[derive(Deserialize)]
struct LocationQuery {
    #[serde(rename = "location[directory]")]
    directory: Option<String>,
}
async fn catalog(g: Gateway, scope: Scope, q: LocationQuery, kind: &'static str) -> Output {
    let e = g.entry(&scope).await?;
    if e.host.is_some() {
        let directory = match q.directory.as_deref().filter(|dir| !dir.is_empty()) {
            Some(dir) => Some(e.directory(dir).ok_or(LOCATION)?),
            None => e.roots.first().cloned(),
        };
        if let Some(dir) = directory.and_then(|path| path.to_str().map(str::to_owned)) {
            let gateway = g.clone();
            let entry = e.clone();
            let result =
                tokio::spawn(async move { crate::acp::warm_catalog(&gateway, &entry, &dir).await });
            if let Err(failure) = result.await.map_err(|_| INTERNAL)? {
                tracing::warn!(harness = %e.id, tag = failure.1, "ACP catalog setup failed");
            }
        }
    }
    g.run(move|c|{
        let e=c.scope(scope.0.as_deref())?;
        if let Some(ref dir)=q.directory && !dir.is_empty(){e.directory(dir).ok_or(LOCATION)?;}
        if e.host.is_some(){let value=crate::acp::catalog::location(&c.db,&e,q.directory.as_deref(),kind)?;return Ok(Json(json!({"data":value}))); }
        let model=json!({"modelID":"echo","providerID":"mock","name":"Mock Echo","enabled":true,"status":"active","capabilities":{"input":["text"]}});
        let list=match(kind,e.id.as_str()){
            ("agent","mock")=>json!([{"id":"build","name":"build","mode":"primary","model":{"id":"echo","providerID":"mock"}}]),
            ("model","mock")=>json!([model]),("default","mock")=>model,("default",_)=>Value::Null,_=>json!([]),
        };
        Ok(Json(json!({"data":list})))
    }).await
}
async fn agents(
    State(g): State<Gateway>,
    Extension(s): Extension<Scope>,
    Query(q): Query<LocationQuery>,
) -> Output {
    catalog(g, s, q, "agent").await
}
async fn models(
    State(g): State<Gateway>,
    Extension(s): Extension<Scope>,
    Query(q): Query<LocationQuery>,
) -> Output {
    catalog(g, s, q, "model").await
}
async fn default_model(
    State(g): State<Gateway>,
    Extension(s): Extension<Scope>,
    Query(q): Query<LocationQuery>,
) -> Output {
    catalog(g, s, q, "default").await
}

async fn events(State(g): State<Gateway>) -> Api<Response> {
    let rx = g.run(|c| Ok(c.events.subscribe())).await?;
    let stop = g.shutdown.subscribe();
    let cadence = Duration::from_secs(15);
    let mut timer = interval_at(Instant::now() + cadence, cadence);
    timer.set_missed_tick_behavior(MissedTickBehavior::Skip);
    let feed = stream::unfold(
        (true, rx, timer, stop),
        |(first, mut rx, mut timer, mut stop)| async move {
            if *stop.borrow() {
                return None;
            }
            let bytes = if first {
                Bytes::from_static(b"data: {\"type\":\"server.connected\"}\n\n")
            } else {
                tokio::select! {
                    biased;
                    _=stop.changed()=>return None,
                    _=timer.tick()=>Bytes::from_static(b": heartbeat\n\n"),
                    event=rx.recv()=>Bytes::from(format!("data: {}\n\n",event.ok()?)),
                }
            };
            Some((Ok::<_, Infallible>(bytes), (false, rx, timer, stop)))
        },
    );
    Ok((
        [
            (header::CONTENT_TYPE, "text/event-stream"),
            (header::CACHE_CONTROL, "no-cache"),
        ],
        Body::from_stream(feed),
    )
        .into_response())
}
