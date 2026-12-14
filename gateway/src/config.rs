use anyhow::{Context, Result, bail, ensure};
use serde::Deserialize;
use std::{
    collections::BTreeMap,
    env,
    ffi::OsStr,
    fs,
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
        Self::parse(&source)
    }

    pub fn parse(source: &str) -> Result<Self> {
        // TOML diagnostics can quote the source, including credentials.
        let mut cfg: Self = toml::from_str(source)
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
        let path_env = env::var_os("PATH");
        self.registry_with_path(path, enable_mock, path_env.as_deref())
    }

    pub(crate) fn registry_with_path(
        &self,
        path: &Path,
        enable_mock: bool,
        path_env: Option<&OsStr>,
    ) -> Result<Vec<Entry>> {
        let mut entries = Vec::new();
        let fallback = Harness::default();
        let defaults = [
            ("opencode", "OpenCode"),
            ("antigravity", "AntiGravity"),
            ("claude", "Claude"),
            ("codex", "Codex"),
            ("deepseek", "DeepSeek"),
            ("muse", "Muse"),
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
            let default_name = defaults.iter().find(|d| d.0 == id).map(|d| d.1);
            let name = default_name.unwrap_or(if mock { "Mock Echo" } else { id });
            let (exe, default_args) = resolve_harness_command(id, h, path, path_env);
            if !mock && exe.is_none() {
                continue;
            }
            let args = h.args.clone().unwrap_or(default_args);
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

fn resolve_harness_command(
    id: &str,
    h: &Harness,
    config: &Path,
    path_env: Option<&OsStr>,
) -> (Option<PathBuf>, Vec<String>) {
    if let Some(cmd) = h.command.as_deref() {
        let exe = installed_in(cmd, config, path_env);
        // Bare `muse-acp` still wraps the `muse` CLI on PATH.
        if id == "muse"
            && !cmd.contains('/')
            && cmd == "muse-acp"
            && installed_in("muse", config, path_env).is_none()
        {
            return (None, vec![]);
        }
        let default_args = match id {
            "opencode" | "antigravity" => vec!["acp".into()],
            "deepseek" if Path::new(cmd).file_name() == Some(OsStr::new("dsh")) => {
                vec!["--profile".into(), "acp".into()]
            }
            _ => vec![],
        };
        return (exe, default_args);
    }

    match id {
        "opencode" => (
            installed_in("opencode", config, path_env),
            vec!["acp".into()],
        ),
        "antigravity" => (installed_in("agy", config, path_env), vec!["acp".into()]),
        "claude" => (installed_in("claude-agent-acp", config, path_env), vec![]),
        "codex" => (installed_in("codex-acp", config, path_env), vec![]),
        "deepseek" => {
            if let Some(exe) = installed_in("deepseek-harness-acp", config, path_env) {
                (Some(exe), vec![])
            } else {
                (
                    installed_in("dsh", config, path_env),
                    vec!["--profile".into(), "acp".into()],
                )
            }
        }
        "muse" => {
            // Require both the ACP bridge and the underlying `muse` CLI on PATH.
            match (
                installed_in("muse-acp", config, path_env),
                installed_in("muse", config, path_env),
            ) {
                (Some(exe), Some(_)) => (Some(exe), vec![]),
                _ => (None, vec![]),
            }
        }
        _ => (None, vec![]),
    }
}

fn installed_in(cmd: &str, config: &Path, path_env: Option<&OsStr>) -> Option<PathBuf> {
    let executable = |p: &PathBuf| {
        p.metadata()
            .is_ok_and(|m| m.is_file() && m.permissions().mode() & 0o111 != 0)
    };
    if cmd.contains('/') {
        return Some(config.parent()?.join(cmd)).filter(executable);
    }
    env::split_paths(path_env?)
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

#[cfg(test)]
mod tests {
    use super::*;

    fn make_bin(dir: &Path, name: &str) -> PathBuf {
        let path = dir.join(name);
        fs::write(&path, "#!/bin/sh\nexit 0\n").unwrap();
        let mut perms = fs::metadata(&path).unwrap().permissions();
        perms.set_mode(0o755);
        fs::set_permissions(&path, perms).unwrap();
        path
    }

    #[test]
    fn deepseek_prefers_acp_bridge_and_falls_back_to_dsh_profile() {
        let tmp = tempfile::tempdir().unwrap();
        let cfg_path = tmp.path().join("config.toml");
        fs::write(&cfg_path, "").unwrap();
        let cfg = Config::default();

        // Only `dsh` installed: falls back to `dsh --profile acp`.
        let bin_dsh = tmp.path().join("bin-dsh");
        fs::create_dir_all(&bin_dsh).unwrap();
        let dsh_path = make_bin(&bin_dsh, "dsh");
        let entries = cfg
            .registry_with_path(&cfg_path, false, Some(bin_dsh.as_os_str()))
            .unwrap();
        let ds = entries
            .iter()
            .find(|e| e.id == "deepseek")
            .expect("deepseek detected via dsh");
        assert_eq!(ds.name, "DeepSeek");
        let (prog, args) = ds.host.as_ref().unwrap().launch();
        assert_eq!(prog, dsh_path.as_path());
        assert_eq!(args, &["--profile", "acp"]);

        // Both `deepseek-harness-acp` and `dsh` installed: prefers `deepseek-harness-acp`.
        let acp_path = make_bin(&bin_dsh, "deepseek-harness-acp");
        let entries = cfg
            .registry_with_path(&cfg_path, false, Some(bin_dsh.as_os_str()))
            .unwrap();
        let ds = entries
            .iter()
            .find(|e| e.id == "deepseek")
            .expect("deepseek detected via deepseek-harness-acp");
        assert_eq!(ds.name, "DeepSeek");
        let (prog, args) = ds.host.as_ref().unwrap().launch();
        assert_eq!(prog, acp_path.as_path());
        assert!(args.is_empty());
    }

    #[test]
    fn muse_requires_both_muse_acp_and_muse_cli_for_autodetect() {
        let tmp = tempfile::tempdir().unwrap();
        let cfg_path = tmp.path().join("config.toml");
        fs::write(&cfg_path, "").unwrap();
        let cfg = Config::default();

        // Only `muse-acp` on PATH -> must not be registered.
        let only_acp = tmp.path().join("only-acp");
        fs::create_dir_all(&only_acp).unwrap();
        make_bin(&only_acp, "muse-acp");
        let entries = cfg
            .registry_with_path(&cfg_path, false, Some(only_acp.as_os_str()))
            .unwrap();
        assert!(entries.iter().all(|e| e.id != "muse"));

        // Only `muse` on PATH -> must not be registered.
        let only_cli = tmp.path().join("only-cli");
        fs::create_dir_all(&only_cli).unwrap();
        make_bin(&only_cli, "muse");
        let entries = cfg
            .registry_with_path(&cfg_path, false, Some(only_cli.as_os_str()))
            .unwrap();
        assert!(entries.iter().all(|e| e.id != "muse"));

        // Both `muse-acp` and `muse` on PATH -> registered with display name "Muse".
        let both = tmp.path().join("both");
        fs::create_dir_all(&both).unwrap();
        let acp_path = make_bin(&both, "muse-acp");
        make_bin(&both, "muse");
        let entries = cfg
            .registry_with_path(&cfg_path, false, Some(both.as_os_str()))
            .unwrap();
        let muse = entries
            .iter()
            .find(|e| e.id == "muse")
            .expect("muse detected when both binaries exist");
        assert_eq!(muse.name, "Muse");
        let (prog, args) = muse.host.as_ref().unwrap().launch();
        assert_eq!(prog, acp_path.as_path());
        assert!(args.is_empty());
    }

    #[test]
    fn explicit_deepseek_and_muse_overrides_work() {
        let tmp = tempfile::tempdir().unwrap();
        let work = tmp.path().join("work");
        fs::create_dir_all(&work).unwrap();
        let custom_ds = make_bin(tmp.path(), "custom-dsh");
        let custom_muse = make_bin(tmp.path(), "custom-muse");
        let cfg_path = tmp.path().join("config.toml");
        fs::write(
            &cfg_path,
            format!(
                r#"
[harnesses.deepseek]
command = "{}"
args = ["--profile", "custom"]
workspace_roots = ["{}"]

[harnesses.muse]
command = "{}"
name = "Muse Custom"
workspace_roots = ["{}"]
"#,
                custom_ds.display(),
                work.display(),
                custom_muse.display(),
                work.display(),
            ),
        )
        .unwrap();
        let cfg = Config::load(&cfg_path).unwrap();
        let entries = cfg
            .registry_with_path(&cfg_path, false, Some(OsStr::new("")))
            .unwrap();

        let ds = entries.iter().find(|e| e.id == "deepseek").unwrap();
        assert_eq!(ds.name, "DeepSeek");
        assert_eq!(
            ds.host.as_ref().unwrap().launch(),
            (
                custom_ds.as_path(),
                &["--profile".to_string(), "custom".to_string()][..]
            )
        );

        let muse = entries.iter().find(|e| e.id == "muse").unwrap();
        assert_eq!(muse.name, "Muse Custom");
        assert_eq!(
            muse.host.as_ref().unwrap().launch().0,
            custom_muse.as_path()
        );
    }
}
