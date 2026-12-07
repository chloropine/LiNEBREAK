use super::{add, add_local_skills, integration, project, skill_frontmatter};
use crate::{config::Entry, files};
use rustix::fs::OFlags;
use serde_json::{Value, json};
use std::{
    collections::BTreeMap,
    fs::{self, File},
    io::BufReader,
    path::{Component, Path, PathBuf},
};
use uuid::Uuid;

pub(super) fn detect(
    e: &Entry,
    home: &Path,
    dir: Option<&Path>,
    kind: &str,
    items: &mut Vec<Value>,
) {
    if !matches!(kind, "skill" | "mcp" | "integration") {
        return;
    }
    let (state, config) = match std::env::var_os("CLAUDE_CONFIG_DIR").map(PathBuf::from) {
        Some(config) => (config.join(".claude.json"), config),
        None => (home.join(".claude.json"), home.join(".claude")),
    };
    let config = config.canonicalize().unwrap_or(config);
    let env = |name: &str| std::env::var_os(name).is_some_and(|s| !s.is_empty());
    if let Some(dir) = dir.filter(|_| kind == "skill") {
        add_local_skills(e, dir, items);
    }
    let profile = Profile::read(e, dir, &config, read_json(&state));
    profile.append(kind, items, env);
}

fn regular(path: &Path) -> Option<File> {
    let file = files::pinned(path, OFlags::RDONLY).ok()?;
    file.metadata().ok()?.is_file().then_some(file)
}

fn read_json(path: &Path) -> Value {
    regular(path)
        .and_then(|f| serde_json::from_reader(BufReader::new(f)).ok())
        .unwrap_or(Value::Null)
}

fn children(path: &Path) -> Vec<(String, bool)> {
    let Ok(parent) = files::pinned(path, OFlags::RDONLY | OFlags::DIRECTORY) else {
        return vec![];
    };
    let Ok(entries) = fs::read_dir(files::fdpath(&parent)) else {
        return vec![];
    };
    let mut result = entries
        .flatten()
        .filter_map(|entry| {
            let kind = entry.file_type().ok()?;
            if !kind.is_dir() && !kind.is_file() {
                return None;
            }
            Some((entry.file_name().into_string().ok()?, kind.is_dir()))
        })
        .collect::<Vec<_>>();
    result.sort_unstable();
    result
}

struct Profile<'a> {
    config: &'a Path,
    state: Value,
    // Closest workspace first, stopping at the harness boundary.
    directories: Vec<&'a Path>,
    settings: Vec<Value>,
}

impl<'a> Profile<'a> {
    fn read(e: &Entry, dir: Option<&'a Path>, config: &'a Path, state: Value) -> Self {
        let directories = dir
            .into_iter()
            .flat_map(Path::ancestors)
            .take_while(|d| e.roots.iter().any(|root| d.starts_with(root)))
            .collect::<Vec<_>>();
        let settings = directories
            .iter()
            .flat_map(|dir| {
                [".claude/settings.local.json", ".claude/settings.json"].map(|p| dir.join(p))
            })
            .chain(std::iter::once(config.join("settings.json")))
            .map(|path| read_json(&path))
            .collect();
        Self {
            config,
            state,
            directories,
            settings,
        }
    }

    fn setting(&self, section: &str, key: &str) -> Option<&Value> {
        self.settings.iter().find_map(|s| s[section].get(key))
    }

    fn append(&self, kind: &str, items: &mut Vec<Value>, has_env: impl Fn(&str) -> bool) {
        match kind {
            "integration" => {
                let configured = |key| {
                    has_env(key)
                        || self
                            .setting("env", key)
                            .and_then(Value::as_str)
                            .is_some_and(|s| !s.trim().is_empty())
                };
                let method =
                    if configured("ANTHROPIC_API_KEY") || configured("ANTHROPIC_AUTH_TOKEN") {
                        Some("key")
                    } else if configured("CLAUDE_CODE_OAUTH_TOKEN")
                        || self.state["oauthAccount"]
                            .as_object()
                            .is_some_and(|a| !a.is_empty())
                    {
                        Some("oauth")
                    } else {
                        None
                    };
                if let Some(method) = method {
                    integration(items, "anthropic", "Anthropic", Some(method));
                }
            }
            "mcp" => {
                for dir in &self.directories {
                    if let Some(path) = dir.to_str() {
                        mcp(items, &self.state["projects"][path]["mcpServers"], None);
                    }
                    let config = read_json(&dir.join(".mcp.json"));
                    mcp(items, &config["mcpServers"], None);
                }
                for settings in &self.settings {
                    mcp(items, &settings["mcpServers"], None);
                }
                mcp(items, &self.state["mcpServers"], None);
            }
            "skill" => {
                for dir in self
                    .directories
                    .iter()
                    .map(|dir| dir.join(".claude"))
                    .chain([self.config.to_owned()])
                {
                    skills(items, &dir.join("skills"), "");
                    commands(items, &dir.join("commands"), "");
                }
                let account = &self.state["oauthAccount"];
                if let (Some(org), Some(user)) = (
                    uuid(&account["organizationUuid"]),
                    uuid(&account["accountUuid"]),
                ) {
                    let source = self
                        .config
                        .join("skills/synced")
                        .join(format!("{org}_{user}"));
                    skills(items, &source, "anthropic-skills:");
                }
            }
            _ => return,
        }
        for (id, path) in self.plugins() {
            let manifest = read_json(&path.join(".claude-plugin/plugin.json"));
            let slug = id.split('@').next().unwrap_or(&id);
            let name = manifest["name"]
                .as_str()
                .filter(|s| !s.trim().is_empty())
                .unwrap_or(slug);
            match kind {
                "integration" => integration(items, name, name, None),
                "skill" => {
                    let prefix = format!("{name}:");
                    skill_file(items, &path.join("SKILL.md"), slug, &prefix, false);
                    for root in components(&path, "skills", &manifest["skills"]) {
                        if let Some(parent) = root.parent()
                            && root.file_name().is_some_and(|f| f == "SKILL.md")
                        {
                            let fallback =
                                parent.file_name().and_then(|n| n.to_str()).unwrap_or(slug);
                            skill_file(items, &root, fallback, &prefix, false);
                        } else {
                            skills(items, &root, &prefix);
                        }
                    }
                    for root in components(&path, "commands", &manifest["commands"]) {
                        commands(items, &root, &prefix);
                    }
                }
                "mcp" => {
                    for source in components(&path, ".mcp.json", &manifest["mcpServers"]) {
                        let config = read_json(&source);
                        mcp(
                            items,
                            config.get("mcpServers").unwrap_or(&config),
                            Some(name),
                        );
                    }
                    mcp(items, &manifest["mcpServers"], Some(name));
                }
                _ => (),
            }
        }
    }

    fn plugins(&self) -> BTreeMap<String, PathBuf> {
        let root = self.config.join("plugins");
        let registry = read_json(&root.join("installed_plugins.json"));
        let mut installed = BTreeMap::new();
        for (id, entries) in registry["plugins"].as_object().into_iter().flatten() {
            if self.setting("enabledPlugins", id) == Some(&Value::Bool(false)) {
                continue;
            }
            let matching_rank = |install: &Value| match install["scope"].as_str() {
                Some("project" | "local") => self
                    .directories
                    .iter()
                    .position(|dir| install["projectPath"].as_str().map(Path::new) == Some(*dir)),
                None | Some("user" | "managed") => Some(self.directories.len()),
                _ => None,
            };
            let candidates = entries
                .as_array()
                .map(Vec::as_slice)
                .unwrap_or_else(|| std::slice::from_ref(entries));
            if let Some((_, path)) = candidates
                .iter()
                .filter_map(|install| {
                    let rank = matching_rank(install)?;
                    let path = Path::new(install["installPath"].as_str()?)
                        .canonicalize()
                        .ok()?;
                    (path != root && path.starts_with(&root) && path.is_dir())
                        .then_some((rank, path))
                })
                .min_by_key(|(rank, _)| *rank)
            {
                installed.insert(id.clone(), path);
            }
        }
        installed
    }
}

fn uuid(value: &Value) -> Option<Uuid> {
    Uuid::parse_str(value.as_str()?).ok()
}

fn skill_file(items: &mut Vec<Value>, path: &Path, fallback: &str, prefix: &str, command: bool) {
    let Some(file) = regular(path) else { return };
    let metadata = skill_frontmatter(file).unwrap_or_default();
    let name = if command {
        fallback
    } else {
        metadata.name.as_deref().unwrap_or(fallback)
    };
    let id = if name.starts_with(prefix) {
        name.to_owned()
    } else {
        format!("{prefix}{name}")
    };
    if let Some(item) = project(
        "skill",
        &json!({"id":id,"name":id,"description":metadata.description}),
    ) {
        add(items, "id", item);
    }
}

fn skills(items: &mut Vec<Value>, root: &Path, prefix: &str) {
    for (name, _) in children(root).into_iter().filter(|(_, dir)| *dir) {
        skill_file(
            items,
            &root.join(&name).join("SKILL.md"),
            &name,
            prefix,
            false,
        );
    }
}

fn commands(items: &mut Vec<Value>, root: &Path, prefix: &str) {
    if let Some(name) = root
        .file_name()
        .and_then(|n| n.to_str())
        .and_then(|s| s.strip_suffix(".md"))
        && !root.is_dir()
    {
        skill_file(items, root, name, prefix, true);
        return;
    }
    for (name, dir) in children(root) {
        let path = root.join(&name);
        if dir {
            commands(items, &path, &format!("{prefix}{name}:"));
        } else if let Some(stem) = name.strip_suffix(".md") {
            skill_file(items, &path, stem, prefix, true);
        }
    }
}

fn components(root: &Path, standard: &str, configured: &Value) -> Vec<PathBuf> {
    std::iter::once(standard)
        .chain(configured.as_str())
        .chain(
            configured
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(Value::as_str),
        )
        .map(Path::new)
        .filter(|p| {
            !p.as_os_str().is_empty()
                && p.components()
                    .all(|c| matches!(c, Component::Normal(_) | Component::CurDir))
        })
        .map(|p| root.join(p))
        .collect()
}

fn mcp(items: &mut Vec<Value>, servers: &Value, plugin: Option<&str>) {
    for (name, config) in servers.as_object().into_iter().flatten() {
        if !config.is_object() || name.trim().is_empty() {
            continue;
        }
        let status = if config["enabled"] == false {
            "disabled"
        } else {
            "pending"
        };
        let mut item = json!({"name":name,"status":{"status":status}});
        if let Some(plugin) = plugin {
            item["name"] = json!(format!("plugin:{plugin}:{name}"));
            item["integrationID"] = json!(plugin);
        }
        add(items, "name", item);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn write(path: &Path, text: &str) {
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(path, text).unwrap();
    }

    #[test]
    fn projects_claude_inventory_without_exposing_credentials_or_foreign_sources() {
        let fixture = tempfile::tempdir().unwrap();
        let home = fixture.path();
        let config = home.join("claude");
        let work = home.join("work");
        let location = work.join("sub");
        let outside = home.join("outside");
        fs::create_dir_all(&location).unwrap();
        let entry = Entry {
            host: None,
            id: "claude".into(),
            name: "Claude".into(),
            icon: None,
            order: None,
            roots: vec![work.clone()],
            skill_dirs: vec![],
        };
        let state = json!({
            "oauthAccount": {
                "organizationUuid":"10000000-0000-4000-8000-000000000001",
                "accountUuid":"20000000-0000-4000-8000-000000000002",
                "emailAddress":"private@example.test"
            },
            "mcpServers":{"shared":{"command":"fixture-private-command"},"global":{"url":"https://example.test/fixture-secret"}},
            "projects":{
                (work.to_str().unwrap()):{"mcpServers":{"shared":{"enabled":false},"local":{"env":{"KEY":"fixture-secret"}}}},
                (outside.to_str().unwrap()):{"mcpServers":{"foreign":{"command":"fixture-private-command"}}}
            }
        });
        write(
            &config.join("settings.json"),
            r#"{"mcpServers":{"settings":{"headers":{"Authorization":"fixture-secret"}}},"enabledPlugins":{"disabled@market":false}}"#,
        );
        write(
            &work.join(".mcp.json"),
            r#"{"mcpServers":{"shared":{"command":"fixture-private-command"},"project":{"command":"fixture-private-command"}}}"#,
        );
        write(&outside.join("SKILL.md"), "---\nname: foreign\n---\n");
        std::os::unix::fs::symlink(&outside, location.join(".claude")).unwrap();
        write(
            &work.join(".claude/skills/work/SKILL.md"),
            "---\nname: workspace-review\ndescription: Review changes\n---\nfixture-secret",
        );
        write(&config.join("commands/team/audit.md"), "fixture-secret");
        let synced = config.join("skills/synced");
        write(&synced.join("10000000-0000-4000-8000-000000000001_20000000-0000-4000-8000-000000000002/synced-review/SKILL.md"), "---\ndescription: Review centrally\n---\nfixture-secret");
        write(
            &synced.join("another-account/foreign-sync/SKILL.md"),
            "---\nname: foreign-sync\n---\n",
        );
        let plugin = config.join("plugins/cache/market/tools/1");
        write(
            &plugin.join(".claude-plugin/plugin.json"),
            r#"{"name":"tools","skills":"./extra-skills","mcpServers":"./servers.json"}"#,
        );
        write(
            &plugin.join("extra-skills/check/SKILL.md"),
            "---\nname: verify\n---\nfixture-secret",
        );
        write(
            &plugin.join("servers.json"),
            r#"{"docs":{"args":["fixture-secret"]}}"#,
        );
        write(
            &config.join("plugins/installed_plugins.json"),
            &json!({"plugins":{
                "tools@market":[{"scope":"project","projectPath":work,"installPath":plugin}],
                "disabled@market":[{"scope":"user","installPath":plugin}],
                "foreign@market":[{"scope":"local","projectPath":outside,"installPath":plugin}],
                "outside@market":[{"scope":"user","installPath":outside}]
            }})
            .to_string(),
        );

        let profile = Profile::read(&entry, Some(&location), &config, state);
        let mut mcp = vec![json!({"name":"global","status":{"status":"connected"}})];
        let mut accounts = vec![];
        let mut skills = vec![];
        profile.append("mcp", &mut mcp, |_| false);
        profile.append("integration", &mut accounts, |_| false);
        profile.append("skill", &mut skills, |_| false);
        assert_eq!(
            json!(mcp),
            json!([
                {"name":"global","status":{"status":"connected"}},
                {"name":"shared","status":{"status":"disabled"}},
            {"name":"local","status":{"status":"pending"}},
                {"name":"project","status":{"status":"pending"}},
                {"name":"settings","status":{"status":"pending"}},
            {"name":"plugin:tools:docs","status":{"status":"pending"},"integrationID":"tools"}
            ])
        );
        assert_eq!(
            json!(accounts),
            json!([
                {"id":"anthropic","name":"Anthropic","connections":[{"type":"credential","label":"Anthropic","method":"oauth"}]},
            {"id":"tools","name":"tools","connections":[]}
            ])
        );
        assert_eq!(
            json!(skills),
            json!([
                {"id":"workspace-review","name":"workspace-review","description":"Review changes"},
                {"id":"team:audit","name":"team:audit"},
                {"id":"anthropic-skills:synced-review","name":"anthropic-skills:synced-review","description":"Review centrally"},
                {"id":"tools:verify","name":"tools:verify"}
            ])
        );
        let public = json!([mcp, accounts, skills]).to_string();
        for value in [
            "fixture-secret",
            "fixture-private-command",
            "private@example.test",
            "foreign",
            "installPath",
        ] {
            assert!(!public.contains(value));
        }

        let mut accounts = vec![];
        Profile::read(&entry, None, &config, Value::Null).append(
            "integration",
            &mut accounts,
            |name| name == "ANTHROPIC_API_KEY",
        );
        assert_eq!(accounts[0]["connections"][0]["method"], "key");
        assert_eq!(accounts.len(), 1);
    }
}
