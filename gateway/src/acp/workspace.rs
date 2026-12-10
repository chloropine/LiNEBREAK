//! Location-scoped projections of advertised adapter data. Keep credentials and
//! transport configuration out of the public inventory by selecting wire fields.
mod claude;
mod deepseek;
pub(super) mod muse;

use super::{Failure, UNSUPPORTED, current, host};
use crate::{config::Entry, files, http::Scope, sessions::Output, store::*};
use axum::{
    Extension, Json,
    extract::{Path as Param, Query, State},
    http::StatusCode,
};
use rusqlite::{Connection, OptionalExtension, Transaction, params};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    fs::File,
    io::{BufRead, BufReader},
    path::{Path, PathBuf},
};

const EXT: &str = "cc.linebreak/catalog";
#[derive(Deserialize)]
pub struct Location {
    #[serde(rename = "location[directory]")]
    directory: Option<String>,
}
fn directory(e: &Entry, requested: Option<&str>) -> Api<Option<PathBuf>> {
    match requested
        .filter(|d| !d.is_empty())
        .or_else(|| e.roots.first()?.to_str())
    {
        Some(dir) => Ok(Some(e.directory(dir).ok_or(LOCATION)?)),
        None => Ok(None),
    }
}
fn fields(v: &Value, required: &[&str], optional: &[&str]) -> Option<Value> {
    let mut result = json!({});
    for &k in required {
        result[k] = json!(v[k].as_str().filter(|s| !s.trim().is_empty())?);
    }
    for &k in optional {
        if let Some(s) = v[k].as_str() {
            result[k] = json!(s);
        }
    }
    Some(result)
}
fn project(kind: &str, v: &Value) -> Option<Value> {
    match kind {
        "command" => fields(v, &["name"], &["description"]),
        "skill" => fields(v, &["id", "name"], &["description"]),
        "mcp" => {
            let mut item = fields(v, &["name"], &["integrationID"])?;
            item["status"] = fields(&v["status"], &["status"], &[])?;
            Some(item)
        }
        "integration" => {
            let mut item = fields(v, &["id", "name"], &[])?;
            let connections = v["connections"]
                .as_array()?
                .iter()
                .filter_map(|c| fields(c, &["type"], &["label", "method", "name"]))
                .collect::<Vec<_>>();
            item["connections"] = json!(connections);
            Some(item)
        }
        _ => None,
    }
}
fn save(tx: &Transaction, h: &str, dir: &str, kind: &str, input: &Value) -> Api<()> {
    if let Some(items) = input.as_array() {
        let rows = items
            .iter()
            .filter_map(|v| project(kind, v))
            .collect::<Vec<_>>();
        tx.execute("INSERT INTO location_catalogs VALUES(?,?,?,?) ON CONFLICT(harness_id,directory,kind) DO UPDATE SET items=excluded.items",params![h,dir,kind,serde_json::to_string(&rows)?])?;
    }
    Ok(())
}
fn supports(caps: &Value, op: &str) -> bool {
    caps["_meta"][EXT]["mcpOperations"]
        .as_array()
        .is_some_and(|ops| ops.iter().any(|v| v == op))
}
pub fn initialized(tx: &Transaction, h: &str, dir: &str, caps: &Value) -> Api<()> {
    let ops: Vec<_> = ["connect", "disconnect"]
        .into_iter()
        .filter(|op| supports(caps, op))
        .collect();
    tx.execute("INSERT INTO location_catalogs VALUES(?,?,'mcpOperations',?) ON CONFLICT(harness_id,directory,kind) DO UPDATE SET items=excluded.items",params![h,dir,serde_json::to_string(&ops)?])?;
    snapshot(tx, h, dir, caps)
}
pub fn snapshot(tx: &Transaction, h: &str, dir: &str, value: &Value) -> Api<()> {
    let meta = &value["_meta"][EXT];
    for (field, kind) in [
        ("skills", "skill"),
        ("mcp", "mcp"),
        ("integrations", "integration"),
    ] {
        if let Some(items) = meta.get(field) {
            save(tx, h, dir, kind, items)?;
        }
    }
    if let Some(commands) = value.get("availableCommands") {
        save(tx, h, dir, "command", commands)?;
    }
    Ok(())
}
pub fn session_snapshot(tx: &Transaction, sid: &str, value: &Value) -> Api<()> {
    if value.get("availableCommands").is_some() || value["_meta"].get(EXT).is_some() {
        let (h, dir) = tx.query_row(
            "SELECT harness_id,directory FROM sessions WHERE id=?",
            [sid],
            |r| Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?)),
        )?;
        snapshot(tx, &h, &dir, value)?;
    }
    Ok(())
}
pub fn cached(db: &Connection, h: &str, dir: &str, kind: &str) -> Api<Vec<Value>> {
    let raw: Option<String> = db
        .query_row(
            "SELECT items FROM location_catalogs WHERE harness_id=? AND directory=? AND kind=?",
            params![h, dir, kind],
            |r| r.get(0),
        )
        .optional()?;
    // V3 migrations can contain native command attributes.
    let values: Vec<Value> = serde_json::from_str(raw.as_deref().unwrap_or("[]"))?;
    Ok(values.iter().filter_map(|v| project(kind, v)).collect())
}
#[derive(Default, Deserialize)]
struct Skill {
    name: Option<String>,
    description: Option<String>,
}
fn skill_frontmatter(file: File) -> Option<Skill> {
    let mut lines = BufReader::new(file).lines();
    if lines.next()?.ok()?.trim_end() != "---" {
        return None;
    }
    let mut header = String::new();
    for line in lines {
        let line = line.ok()?;
        if line.trim_end() == "---" {
            return serde_yaml_ng::from_str(&header).ok();
        }
        header.push_str(&line);
        header.push('\n');
    }
    None
}
fn skill(file: File) -> Option<Value> {
    let skill = skill_frontmatter(file)?;
    let name = skill.name?;
    project(
        "skill",
        &json!({"id":name,"name":name,"description":skill.description}),
    )
}
fn add_local_skills(e: &Entry, dir: &Path, items: &mut Vec<Value>) {
    for source in &e.skill_dirs {
        if let Ok(entries) = files::entries(e, &dir.join(source)) {
            for (_, child, is_dir) in entries {
                if is_dir
                    && let Some(s) = files::workspace_file(e, &child.join("SKILL.md"))
                        .ok()
                        .and_then(skill)
                    && !items.iter().any(|i| i["id"] == s["id"])
                {
                    items.push(s);
                }
            }
        }
    }
}

// These are the adapter's own files. Read only regular files in known
// locations, and project names and coarse status instead of configuration values.
fn adapter_file(path: &Path) -> Option<File> {
    let path = path.parent()?.canonicalize().ok()?.join(path.file_name()?);
    let file = files::pinned(&path, rustix::fs::OFlags::RDONLY).ok()?;
    file.metadata().ok()?.is_file().then_some(file)
}

fn json_file(path: &Path) -> Option<Value> {
    serde_json::from_reader(BufReader::new(adapter_file(path)?)).ok()
}

fn toml_file(path: &Path) -> Option<Value> {
    use std::io::Read;
    let mut text = String::new();
    adapter_file(path)?.read_to_string(&mut text).ok()?;
    let parsed = toml::from_str::<toml::Value>(&text).ok()?;
    serde_json::to_value(parsed).ok()
}

fn add(items: &mut Vec<Value>, key: &str, item: Value) {
    if !items.iter().any(|v| v[key] == item[key]) {
        items.push(item);
    }
}

fn mcp(items: &mut Vec<Value>, servers: &Value) {
    if let Some(servers) = servers.as_object() {
        for (name, entry) in servers {
            if entry.is_object() {
                let status = if entry["enabled"] == false {
                    "disabled"
                } else {
                    "pending"
                };
                add(
                    items,
                    "name",
                    json!({"name":name,"status":{"status":status}}),
                );
            }
        }
    }
}

fn integration(items: &mut Vec<Value>, id: &str, name: &str, method: Option<&str>) {
    let connections = method.map_or_else(Vec::new, |method| {
        vec![json!({"type":"credential","method":method,"label":name})]
    });
    let row = json!({"id":id,"name":name,"connections":connections});
    if let Some(existing) = items.iter_mut().find(|row| row["id"] == id) {
        if method.is_some()
            && existing["connections"]
                .as_array()
                .is_some_and(Vec::is_empty)
        {
            existing["connections"] = row["connections"].clone();
        }
    } else {
        items.push(row);
    }
}

fn global_skills(items: &mut Vec<Value>, directory: &Path) {
    let Ok(parent) = files::pinned(
        directory,
        rustix::fs::OFlags::RDONLY | rustix::fs::OFlags::DIRECTORY,
    ) else {
        return;
    };
    let Ok(entries) = std::fs::read_dir(files::fdpath(&parent)) else {
        return;
    };
    for entry in entries.flatten() {
        if entry.file_type().is_ok_and(|kind| kind.is_dir())
            && let Ok(file) = files::pinned(
                &directory.join(entry.file_name()).join("SKILL.md"),
                rustix::fs::OFlags::RDONLY,
            )
            && file.metadata().is_ok_and(|m| m.is_file())
            && let Some(skill) = skill(file)
        {
            add(items, "id", skill);
        }
    }
}

fn add_detected(e: &Entry, dir: Option<&Path>, kind: &str, items: &mut Vec<Value>) {
    let Some(home) = std::env::var_os("HOME").map(PathBuf::from) else {
        return;
    };
    if e.id == "claude" {
        claude::detect(e, &home, dir, kind, items);
        return;
    }
    if e.id == "deepseek" {
        deepseek::detect(e, &home, dir, kind, items);
        return;
    }
    if e.id == "muse" {
        muse::detect(e, &home, dir, kind, items);
        return;
    }
    let config = std::env::var_os("XDG_CONFIG_HOME")
        .map(PathBuf::from)
        .unwrap_or_else(|| home.join(".config"));
    let data = std::env::var_os("XDG_DATA_HOME")
        .map(PathBuf::from)
        .unwrap_or_else(|| home.join(".local/share"));
    let codex = std::env::var_os("CODEX_HOME")
        .map(PathBuf::from)
        .unwrap_or_else(|| home.join(".codex"));
    let gemini = home.join(".gemini");
    if kind == "skill" {
        if let Some(dir) = dir {
            add_local_skills(e, dir, items);
        }
        let (shared, native): (bool, &[&str]) = match e.id.as_str() {
            "codex" => (true, &[".codex/skills"]),
            "opencode" => (true, &[".opencode/skills", ".opencode/skill"]),
            "antigravity" => (true, &[".agent/skills"]),
            _ => (false, &[]),
        };
        if let Some(dir) = dir {
            for ancestor in dir
                .ancestors()
                .take_while(|d| e.roots.iter().any(|root| d.starts_with(root)))
            {
                for path in native
                    .iter()
                    .copied()
                    .chain(shared.then_some(".agents/skills"))
                {
                    if let Ok(entries) = files::entries(e, &ancestor.join(path)) {
                        for (_, child, is_dir) in entries {
                            if is_dir
                                && let Some(skill) =
                                    files::workspace_file(e, &child.join("SKILL.md"))
                                        .ok()
                                        .and_then(skill)
                            {
                                add(items, "id", skill);
                            }
                        }
                    }
                }
            }
        }
        if shared {
            global_skills(items, &home.join(".agents/skills"));
        }
        match e.id.as_str() {
            "codex" => global_skills(items, &codex.join("skills")),
            "opencode" => {
                global_skills(items, &config.join("opencode/skills"));
                global_skills(items, &config.join("opencode/skill"));
            }
            "antigravity" => global_skills(items, &gemini.join("antigravity-cli/builtin/skills")),
            _ => (),
        }
    } else if kind == "mcp" {
        match e.id.as_str() {
            "codex" => {
                if let Some(v) = toml_file(&codex.join("config.toml")) {
                    mcp(items, &v["mcp_servers"]);
                }
            }
            "opencode" => {
                if let Some(v) = json_file(&config.join("opencode/opencode.json")) {
                    mcp(items, &v["mcp"]);
                }
                if let Some(dir) = dir
                    && let Ok(file) = files::workspace_file(e, &dir.join("opencode.json"))
                    && let Ok(v) = serde_json::from_reader::<_, Value>(file)
                {
                    mcp(items, &v["mcp"]);
                }
            }
            "antigravity" => {
                for path in [
                    "config/mcp_config.json",
                    "antigravity-cli/mcp_config.json",
                    "antigravity-cli/settings.json",
                ] {
                    if let Some(v) = json_file(&gemini.join(path)) {
                        mcp(items, &v["mcpServers"]);
                    }
                }
            }
            _ => (),
        }
    } else if kind == "integration" {
        match e.id.as_str() {
            "codex" => {
                if let Some(v) = json_file(&codex.join("auth.json")) {
                    let method = if v["tokens"]["access_token"]
                        .as_str()
                        .is_some_and(|s| !s.is_empty())
                    {
                        Some("oauth")
                    } else if v["OPENAI_API_KEY"].as_str().is_some_and(|s| !s.is_empty()) {
                        Some("key")
                    } else {
                        None
                    };
                    if let Some(method) = method {
                        integration(items, "openai", "OpenAI", Some(method));
                    }
                }
                if let Some(v) = toml_file(&codex.join("config.toml"))
                    && let Some(plugins) = v["plugins"].as_object()
                {
                    for (id, _) in plugins.iter().filter(|(_, cfg)| cfg["enabled"] != false) {
                        integration(items, id, id, None);
                    }
                }
            }
            "opencode" => {
                if let Some(v) = json_file(&config.join("opencode/opencode.json"))
                    && let Some(providers) = v["provider"].as_object()
                {
                    for (id, provider) in providers {
                        let key = provider["options"]["apiKey"]
                            .as_str()
                            .is_some_and(|s| !s.trim().is_empty());
                        integration(
                            items,
                            id,
                            provider["name"].as_str().unwrap_or(id),
                            key.then_some("key"),
                        );
                    }
                }
                if let Some(v) = json_file(&data.join("opencode/auth.json"))
                    && let Some(providers) = v.as_object()
                {
                    for (id, auth) in providers {
                        let method = match auth["type"].as_str() {
                            Some("oauth") => "oauth",
                            Some("api") => "key",
                            Some("wellknown") => "external",
                            _ => continue,
                        };
                        if let Some(row) = items.iter().find(|row| row["id"] == id.as_str()) {
                            let name = row["name"].as_str().unwrap_or(id).to_owned();
                            integration(items, id, &name, Some(method));
                        } else {
                            integration(items, id, id, Some(method));
                        }
                    }
                }
            }
            "antigravity"
                if adapter_file(&gemini.join("antigravity-cli/antigravity-oauth-token"))
                    .and_then(|f| f.metadata().ok())
                    .is_some_and(|m| m.len() > 0) =>
            {
                integration(items, "google", "Google", Some("oauth"));
            }
            _ => (),
        }
    }
}

pub(super) fn inventory(
    db: &Connection,
    e: &Entry,
    dir: Option<&Path>,
    kind: &str,
) -> Api<Vec<Value>> {
    let mut items = match dir {
        Some(dir) => cached(db, &e.id, dir.to_str().ok_or(LOCATION)?, kind)?,
        None => vec![],
    };
    add_detected(e, dir, kind, &mut items);
    if kind == "command" && e.host.is_some() {
        add(
            &mut items,
            "name",
            json!({"name":"status","description":"Show the session status"}),
        );
    }
    Ok(items)
}

pub async fn list(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Query(q): Query<Location>,
    uri: axum::http::Uri,
) -> Output {
    let kind = uri.path().strip_prefix("/api/").ok_or(BAD)?.to_owned();
    g.run(move |c| {
        let e = c.scope(scope.0.as_deref())?;
        let location = directory(&e, q.directory.as_deref())?;
        let items = inventory(&c.db, &e, location.as_deref(), &kind)?;
        let mut result = json!({"data":items});
        if kind != "command" {
            result["location"] = json!({"directory":location});
        }
        Ok(Json(result))
    })
    .await
}
pub fn descriptor(db: &Connection, e: &Entry) -> Api<Value> {
    let mut result = e.wire();
    let mut caps = result["capabilities"]
        .as_array()
        .cloned()
        .unwrap_or_default();
    if e.host.is_some() && !caps.iter().any(|c| c == "commands") {
        caps.push(json!("commands"));
    }
    let mut stmt = db.prepare(
        "SELECT kind,directory FROM location_catalogs WHERE harness_id=?
        AND (json_array_length(items)>0 OR kind IN ('agent_inventory','model_inventory'))",
    )?;
    for row in stmt.query_map([&e.id], |r| {
        Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
    })? {
        let (kind, dir) = row?;
        if e.directory(&dir).is_none() {
            continue;
        }
        let name = match kind.as_str() {
            "command" => "commands",
            "integration" => "integrations",
            "skill" => "skills",
            "mcp" => "mcp",
            "agent_inventory" => "agents",
            "model_inventory" => "models",
            _ => continue,
        };
        if !caps.iter().any(|s| s == name) {
            caps.push(json!(name));
        }
    }
    for (kind, capability) in [
        ("skill", "skills"),
        ("mcp", "mcp"),
        ("integration", "integrations"),
    ] {
        if !caps.iter().any(|c| c == capability) {
            let mut observed = vec![];
            add_detected(
                e,
                e.roots.first().map(PathBuf::as_path),
                kind,
                &mut observed,
            );
            if !observed.is_empty() {
                caps.push(json!(capability));
            }
        }
    }
    if e.host.is_some() {
        caps.sort_by(|a, b| a.as_str().cmp(&b.as_str()));
    }
    result["capabilities"] = json!(caps);
    Ok(result)
}

pub async fn mcp_action(
    State(g): State<Gateway>,
    Extension(scope): Extension<Scope>,
    Param(name): Param<String>,
    Query(q): Query<Location>,
    uri: axum::http::Uri,
) -> Api<StatusCode> {
    let e = g.entry(&scope).await?;
    let op = if uri.path().ends_with("/connect") {
        "connect"
    } else {
        "disconnect"
    };
    let dir = directory(&e, q.directory.as_deref())?;
    let h = host(&e)?;
    let dir = dir.ok_or(UNSUPPORTED)?;
    let cwd = dir.to_str().ok_or(LOCATION)?.to_owned();
    let (entry, location, server) = (e.clone(), cwd.clone(), name.clone());
    g.run(move |c| {
        current(c, &entry)?;
        let supported = c.db.query_row(
            "SELECT EXISTS(SELECT 1 FROM location_catalogs l,json_each(l.items) op
             WHERE harness_id=? AND directory=? AND kind='mcpOperations' AND op.value=?)",
            params![entry.id, location, op],
            |r| r.get::<_, bool>(0),
        )?;
        if !supported {
            return Err(UNSUPPORTED);
        }
        if !cached(&c.db, &entry.id, &location, "mcp")?
            .iter()
            .any(|v| v["name"] == server)
        {
            return Err(MISSING);
        }
        Ok(())
    })
    .await?;
    let (w, caps) = h.worker_for(&g, Some(&dir)).await?;
    if !supports(&caps, op) {
        return Err(UNSUPPORTED);
    }
    let result = w
        .setup(
            &format!("_cc.linebreak/mcp/{op}"),
            json!({"name":name,"cwd":cwd}),
        )
        .await
        .map_err(Failure::fault)?;
    if !result["_meta"][EXT]["mcp"].is_array() {
        return Err(super::UNAVAILABLE);
    }
    g.run(move |c| {
        current(c, &e)?;
        c.commit(|tx, _| snapshot(tx, &e.id, &cwd, &result))
    })
    .await?;
    Ok(StatusCode::NO_CONTENT)
}

// Claude's system/init message describes the plugins, skills and MCP servers
// actually loaded by its SDK. Subscribe only to that inventory event.
pub fn setup_params(caps: &Value, mut params: Value) -> Value {
    if caps["_meta"]["claudeCode"].is_object() {
        params["_meta"]["claudeCode"]["emitRawSDKMessages"] =
            json!([{"type":"system","subtype":"init"}]);
    }
    params
}
pub fn claude_inventory(params: &Value) -> Option<Value> {
    let message = &params["message"];
    if message["type"] != "system" || message["subtype"] != "init" {
        return None;
    }
    let mut inventory = json!({});
    if let Some(skills) = message["skills"].as_array() {
        inventory["skills"] = json!(
            skills
                .iter()
                .filter_map(Value::as_str)
                .map(|name| json!({"id":name,"name":name}))
                .collect::<Vec<_>>()
        );
    }
    if let Some(servers) = message["mcp_servers"].as_array() {
        inventory["mcp"]=json!(servers.iter().filter_map(|s|{
            let status=s["status"].as_str()?;
            Some(json!({"name":s["name"].as_str()?,"status":{"status":if status=="needs-auth"{"needs_auth"}else{status}}}))
        }).collect::<Vec<_>>());
    }
    if let Some(plugins) = message["plugins"].as_array() {
        inventory["integrations"] = json!(
            plugins
                .iter()
                .filter_map(|p| p["name"].as_str())
                .map(|name| json!({"id":name,"name":name,"connections":[]}))
                .collect::<Vec<_>>()
        );
    }
    Some(json!({"sessionId":params["sessionId"].as_str()?,"update":{"_meta":{(EXT):inventory}}}))
}
