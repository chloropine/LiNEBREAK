use anyhow::{Context, Result, bail, ensure};
use serde::Deserialize;
use std::{
    collections::BTreeMap,
    env, fs,
    net::SocketAddr,
    os::unix::fs::PermissionsExt,
    path::{Path, PathBuf},
};
use url::Url;

#[derive(Default, Deserialize)]
#[serde(default)]
pub struct Config {
    pub server: Server,
    pub auth: Auth,
    pub push: Push,
    pub harnesses: BTreeMap<String, Harness>,
}
#[derive(Default, Deserialize)]
#[serde(default)]
pub struct Push {
    pub relay_origin: Option<String>,
}
#[derive(Deserialize)]
#[serde(default)]
pub struct Server {
    pub workspace_roots: Option<Vec<PathBuf>>,
    pub listen: SocketAddr,
    pub urls: Vec<String>,
    pub default_harness: Option<String>,
    pub data_dir: Option<PathBuf>,
    pub upload_dir: Option<PathBuf>,
}
impl Default for Server {
    fn default() -> Self {
        Self {
            workspace_roots: None,
            listen: ([127, 0, 0, 1], 4096).into(),
            urls: vec![],
            default_harness: None,
            data_dir: None,
            upload_dir: None,
        }
    }
}
#[derive(Default, Deserialize)]
pub struct Auth {
    pub basic: Option<Basic>,
    pub bearer: Option<Bearer>,
}
#[derive(Deserialize)]
pub struct Basic {
    pub username: String,
    pub password_env: String,
}
#[derive(Deserialize)]
pub struct Bearer {
    pub token_env: String,
}
#[derive(Default, Deserialize)]
#[serde(default)]
pub struct Harness {
    pub command: Option<String>,
    pub args: Option<Vec<String>>,
    pub scanner: Option<crate::acp::scanner::Source>,
    pub workspace_roots: Option<Vec<PathBuf>>,
    pub skill_dirs: Vec<PathBuf>,
    pub display_order: Option<i64>,
    pub name: Option<String>,
    pub icon: Option<String>,
}

pub fn default_config() -> Result<PathBuf> {
    Ok(PathBuf::from(env::var_os("HOME").context("HOME is unset")?).join(".linebreak/config.toml"))
}
pub fn identifier(s: &str) -> bool {
    !s.is_empty()
        && s.bytes()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_'))
}

impl Config {
    pub fn load(path: &Path) -> Result<Self> {
        let source = fs::read_to_string(path).context("cannot read LiNEBREAK config")?;
        // TOML diagnostics can quote the source, including credentials.
        let mut cfg: Self = toml::from_str(&source)
            .map_err(|_| anyhow::anyhow!("invalid LiNEBREAK TOML configuration"))?;
        if cfg.server.urls.is_empty()
            && !cfg.server.listen.ip().is_unspecified()
            && cfg.server.listen.port() != 0
        {
            cfg.server
                .urls
                .push(format!("http://{}", cfg.server.listen));
        }
        for raw in &mut cfg.server.urls {
            let url = Url::parse(raw).ok();
            let authority = raw
                .split_once("://")
                .map(|(_, s)| s.strip_suffix('/').unwrap_or(s));
            let valid = authority.is_some_and(|s| {
                !s.is_empty() && !s.contains(['@', '/', '?', '#', '\\']) && !s.ends_with(':')
            }) && !raw.chars().any(|c| c.is_whitespace() || c.is_control());
            let Some(url) = url.filter(|u| {
                valid
                    && matches!(u.scheme(), "http" | "https")
                    && u.host().is_some()
                    && u.port() != Some(0)
            }) else {
                bail!("invalid advertised gateway origin");
            };
            *raw = url.origin().ascii_serialization();
        }
        Ok(cfg)
    }

    pub fn data_dir(&self, path: &Path) -> Result<PathBuf> {
        Ok(match &self.server.data_dir {
            Some(p) => path.parent().unwrap_or(Path::new(".")).join(p),
            None => default_config()?.parent().unwrap().into(),
        })
    }

    pub fn registry(&self, path: &Path, enable_mock: bool) -> Result<Vec<Entry>> {
        let mut entries = Vec::new();
        let fallback = Harness::default();
        let defaults = [
            ("opencode", "OpenCode", "opencode", vec!["acp"]),
            ("antigravity", "AntiGravity", "agy", vec!["acp"]),
            ("claude", "Claude", "claude-agent-acp", vec![]),
            ("codex", "Codex", "codex-acp", vec![]),
        ];
        let mut ids: std::collections::BTreeSet<&str> =
            self.harnesses.keys().map(String::as_str).collect();
        ids.extend(defaults.iter().map(|d| d.0));
        if enable_mock {
            ids.insert("mock");
        }
        for id in ids {
            let h = self.harnesses.get(id).unwrap_or(&fallback);
            ensure!(identifier(id), "invalid configured harness ID");
            let mock = id == "mock";
            let default = defaults.iter().find(|d| d.0 == id);
            let name = default
                .map(|d| d.1)
                .unwrap_or(if mock { "Mock Echo" } else { id });
            let cmd = h.command.as_deref().or(default.map(|d| d.2));
            let exe = cmd.and_then(|cmd| installed(cmd, path));
            if !mock && exe.is_none() {
                continue;
            }
            let args = h.args.clone().unwrap_or_else(|| {
                default
                    .iter()
                    .flat_map(|d| d.3.iter().map(|s| s.to_string()))
                    .collect()
            });
            let secret_env = self
                .auth
                .basic
                .iter()
                .map(|b| b.password_env.clone())
                .chain(self.auth.bearer.iter().map(|b| b.token_env.clone()))
                .collect();
            let host = exe.map(|program| {
                std::sync::Arc::new(crate::acp::Host::new(
                    program,
                    args,
                    secret_env,
                    h.scanner.clone(),
                ))
            });
            let roots = match h
                .workspace_roots
                .as_ref()
                .or(self.server.workspace_roots.as_ref())
            {
                Some(roots) => roots.clone(),
                None if mock => vec![env::current_dir()?],
                None => vec![],
            };
            let mut canonical = Vec::new();
            for root in roots {
                let candidate = path.parent().unwrap_or(Path::new(".")).join(root);
                let root = match candidate.canonicalize() {
                    Ok(dir) if dir.is_dir() && dir.to_str().is_some() => dir,
                    _ if !mock => {
                        tracing::warn!(harness = id, "Skipping inaccessible ACP workspace root");
                        continue;
                    }
                    _ => bail!("invalid mock workspace root"),
                };
                if !canonical.contains(&root) {
                    canonical.push(root);
                }
            }
            entries.push(Entry {
                id: id.into(),
                name: h.name.clone().unwrap_or_else(|| name.into()),
                host,
                icon: h.icon.clone(),
                order: h.display_order,
                roots: canonical,
                skill_dirs: h.skill_dirs.clone(),
            });
        }
        entries.sort_by(|a, b| {
            (a.order.unwrap_or(i64::MAX), &a.id).cmp(&(b.order.unwrap_or(i64::MAX), &b.id))
        });
        Ok(entries)
    }
}
fn installed(cmd: &str, config: &Path) -> Option<PathBuf> {
    let executable = |p: &PathBuf| {
        p.metadata()
            .is_ok_and(|m| m.is_file() && m.permissions().mode() & 0o111 != 0)
    };
    if cmd.contains('/') {
        return Some(config.parent()?.join(cmd)).filter(executable);
    }
    env::split_paths(&env::var_os("PATH")?)
        .map(|p| p.join(cmd))
        .find(executable)
        .and_then(|p| std::path::absolute(p).ok())
}
#[derive(Clone)]
pub struct Entry {
    pub host: Option<std::sync::Arc<crate::acp::Host>>,
    pub id: String,
    pub name: String,
    pub icon: Option<String>,
    pub order: Option<i64>,
    pub roots: Vec<PathBuf>,
    pub skill_dirs: Vec<PathBuf>,
}
impl Entry {
    pub fn directory(&self, raw: &str) -> Option<PathBuf> {
        let path = Path::new(raw);
        if !path.is_absolute() {
            return None;
        }
        let path = path.canonicalize().ok()?;
        (path.is_dir() && self.roots.iter().any(|r| path.starts_with(r))).then_some(path)
    }
    pub fn wire(&self) -> serde_json::Value {
        if let Some(h) = &self.host {
            return h.descriptor(self);
        }
        let mock = self.id == "mock";
        serde_json::json!({"id":self.id,"name":self.name,"icon":self.icon,"status":if mock{"ready"}else{"unavailable"},
            "capabilities":if mock{vec!["create","models","agents"]}else{vec![]}})
    }
}
