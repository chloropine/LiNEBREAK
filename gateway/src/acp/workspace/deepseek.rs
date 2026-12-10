use super::{
    adapter_file, add, add_local_skills, global_skills, integration, json_file, mcp, skill,
};
use crate::{config::Entry, files};
use rustix::fs::OFlags;
use serde_json::{Value, json};
use std::{
    fs,
    io::BufReader,
    path::{Path, PathBuf},
};

pub(super) fn detect(
    e: &Entry,
    home: &Path,
    dir: Option<&Path>,
    kind: &str,
    items: &mut Vec<Value>,
) {
    let dsh_home = std::env::var_os("DSH_HOME")
        .filter(|s| !s.is_empty())
        .map(PathBuf::from)
        .unwrap_or_else(|| home.join(".dsh"));
    let env = |name: &str| std::env::var_os(name).is_some_and(|s| !s.is_empty());
    detect_in(e, home, &dsh_home, dir, kind, items, env);
}

fn detect_in(
    e: &Entry,
    home: &Path,
    dsh_home: &Path,
    dir: Option<&Path>,
    kind: &str,
    items: &mut Vec<Value>,
    has_env: impl Fn(&str) -> bool,
) {
    let dsh_home = dsh_home.canonicalize().unwrap_or_else(|_| dsh_home.into());
    match kind {
        "skill" => {
            if let Some(dir) = dir {
                add_local_skills(e, dir, items);
                for ancestor in dir
                    .ancestors()
                    .take_while(|d| e.roots.iter().any(|root| d.starts_with(root)))
                {
                    for rel in [".dsh/skills", ".agents/skills"] {
                        if let Ok(entries) = files::entries(e, &ancestor.join(rel)) {
                            for (_, child, is_dir) in entries {
                                if is_dir
                                    && let Some(found) =
                                        files::workspace_file(e, &child.join("SKILL.md"))
                                            .ok()
                                            .and_then(skill)
                                {
                                    add(items, "id", found);
                                }
                            }
                        }
                    }
                }
            }
            global_skills(items, &home.join(".agents/skills"));
            global_skills(items, &dsh_home.join("skills"));
            for profile in profile_dirs(&dsh_home) {
                global_skills(items, &profile.join("skills"));
            }
        }
        "mcp" => {
            for base in config_dirs(&dsh_home) {
                for name in [
                    "cordis.patch.yml",
                    "cordis.patch.yaml",
                    "cordis.yml",
                    "cordis.yaml",
                ] {
                    if let Some(v) = yaml_file(&base.join(name)) {
                        cordis_mcp(items, &v);
                    }
                }
                for name in ["settings.yaml", "settings.yml", "config.yaml", "config.yml"] {
                    if let Some(v) = yaml_file(&base.join(name)) {
                        mcp_from_config(items, &v);
                    }
                }
                for name in ["settings.json", "config.json", "mcp.json"] {
                    if let Some(v) = json_file(&base.join(name)) {
                        mcp_from_config(items, &v);
                    }
                }
            }
            if let Some(dir) = dir {
                for ancestor in dir
                    .ancestors()
                    .take_while(|d| e.roots.iter().any(|root| d.starts_with(root)))
                {
                    for rel in [".dsh/mcp.json", ".mcp.json"] {
                        if let Ok(file) = files::workspace_file(e, &ancestor.join(rel))
                            && let Ok(v) = serde_json::from_reader::<_, Value>(BufReader::new(file))
                        {
                            mcp_from_config(items, &v);
                        }
                    }
                }
            }
        }
        "integration" => {
            if has_env("DEEPSEEK_API_KEY") {
                integration(items, "deepseek", "DeepSeek", Some("key"));
            }
            for base in config_dirs(&dsh_home) {
                for name in [
                    ".credentials.yaml",
                    ".credentials.yml",
                    "credentials.yaml",
                    "credentials.yml",
                ] {
                    if let Some(v) = yaml_file(&base.join(name)) {
                        credentials_integrations(items, &v);
                    }
                }
                for name in [".credentials.json", "credentials.json"] {
                    if let Some(v) = json_file(&base.join(name)) {
                        credentials_integrations(items, &v);
                    }
                }
                for name in ["settings.yaml", "settings.yml", "config.yaml", "config.yml"] {
                    if let Some(v) = yaml_file(&base.join(name)) {
                        providers_integrations(items, &v);
                    }
                }
                for name in ["settings.json", "config.json"] {
                    if let Some(v) = json_file(&base.join(name)) {
                        providers_integrations(items, &v);
                    }
                }
                for name in [
                    "cordis.patch.yml",
                    "cordis.patch.yaml",
                    "cordis.yml",
                    "cordis.yaml",
                ] {
                    if let Some(v) = yaml_file(&base.join(name)) {
                        cordis_plugins(items, &v);
                    }
                }
                if let Some(v) = json_file(&base.join("plugins.json")) {
                    cordis_plugins(items, &v);
                }
            }
        }
        _ => (),
    }
}

fn yaml_file(path: &Path) -> Option<Value> {
    let file = adapter_file(path)?;
    serde_yaml_ng::from_reader(BufReader::new(file)).ok()
}

fn config_dirs(dsh_home: &Path) -> Vec<PathBuf> {
    let mut dirs = vec![dsh_home.to_path_buf()];
    dirs.extend(profile_dirs(dsh_home));
    dirs
}

fn profile_dirs(dsh_home: &Path) -> Vec<PathBuf> {
    let root = dsh_home.join("profiles");
    let Ok(parent) = files::pinned(&root, OFlags::RDONLY | OFlags::DIRECTORY) else {
        return vec![];
    };
    let Ok(entries) = fs::read_dir(files::fdpath(&parent)) else {
        return vec![];
    };
    let mut result: Vec<PathBuf> = entries
        .flatten()
        .filter(|entry| entry.file_type().is_ok_and(|kind| kind.is_dir()))
        .map(|entry| root.join(entry.file_name()))
        .collect();
    result.sort();
    result
}

fn mcp_from_config(items: &mut Vec<Value>, value: &Value) {
    for key in ["mcpServers", "mcp_servers", "mcp"] {
        mcp(items, &value[key]);
    }
}

fn is_mcp_plugin(name: &str) -> bool {
    name == "@deepseek-ai/dsh-mcp-client" || name.contains("mcp-client") || name.ends_with("/mcp")
}

fn cordis_mcp(items: &mut Vec<Value>, value: &Value) {
    if let Some(list) = value.as_array() {
        for entry in list {
            let plugin = entry["name"].as_str().unwrap_or("");
            if !is_mcp_plugin(plugin) {
                continue;
            }
            let server_name = entry["config"]["serverName"]
                .as_str()
                .or_else(|| entry["config"]["name"].as_str())
                .or_else(|| entry["id"].as_str())
                .map(str::trim)
                .filter(|s| !s.is_empty());
            if let Some(name) = server_name {
                let status = if entry["disabled"] == true || entry["enabled"] == false {
                    "disabled"
                } else {
                    "pending"
                };
                add(
                    items,
                    "name",
                    json!({"name": name, "status": {"status": status}}),
                );
            }
        }
    } else if let Some(plugins) = value["plugins"].as_object() {
        for (raw_key, config) in plugins {
            let plugin = raw_key
                .split(':')
                .next()
                .unwrap_or(raw_key)
                .trim_start_matches('~');
            if !is_mcp_plugin(plugin) || !config.is_object() {
                continue;
            }
            let server_name = config["serverName"]
                .as_str()
                .or_else(|| config["name"].as_str())
                .or_else(|| raw_key.split(':').nth(1))
                .map(str::trim)
                .filter(|s| !s.is_empty());
            if let Some(name) = server_name {
                let status = if raw_key.starts_with('~')
                    || config["disabled"] == true
                    || config["enabled"] == false
                {
                    "disabled"
                } else {
                    "pending"
                };
                add(
                    items,
                    "name",
                    json!({"name": name, "status": {"status": status}}),
                );
            }
        }
    }
}

fn cordis_plugins(items: &mut Vec<Value>, value: &Value) {
    if let Some(list) = value.as_array() {
        for entry in list {
            if entry["disabled"] == true || entry["enabled"] == false {
                continue;
            }
            let Some(name) = entry["name"]
                .as_str()
                .map(str::trim)
                .filter(|s| !s.is_empty())
            else {
                continue;
            };
            if is_mcp_plugin(name) {
                continue;
            }
            let id = entry["id"]
                .as_str()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or(name);
            integration(items, id, name, None);
        }
    } else if let Some(plugins) = value["plugins"].as_object().or_else(|| value.as_object()) {
        // Avoid interpreting non-plugin config maps (like `providers`) as Cordis plugin maps.
        if value.get("plugins").is_none() && value.get("providers").is_some() {
            return;
        }
        for (raw_key, cfg) in plugins {
            if raw_key.starts_with('~') || cfg["disabled"] == true || cfg["enabled"] == false {
                continue;
            }
            let plugin = raw_key.split(':').next().unwrap_or(raw_key).trim();
            if plugin.is_empty() || is_mcp_plugin(plugin) {
                continue;
            }
            integration(items, plugin, plugin, None);
        }
    }
}

fn friendly_provider(id: &str) -> &str {
    match id {
        "deepseek" | "deepseek-official" => "DeepSeek",
        "openai" => "OpenAI",
        "anthropic" => "Anthropic",
        "openrouter" => "OpenRouter",
        _ => id,
    }
}

fn auth_method(entry: &Value) -> Option<&'static str> {
    if let Some(s) = entry.as_str() {
        return (!s.trim().is_empty()).then_some("key");
    }
    let obj = entry.as_object()?;
    for key in [
        "access_token",
        "accessToken",
        "refresh_token",
        "refreshToken",
        "oauth",
    ] {
        if let Some(v) = obj.get(key)
            && (v.as_str().is_some_and(|s| !s.trim().is_empty())
                || v.as_object().is_some_and(|m| !m.is_empty()))
        {
            return Some("oauth");
        }
    }
    for key in ["apiKey", "api_key", "key", "token", "secret"] {
        if obj
            .get(key)
            .and_then(Value::as_str)
            .is_some_and(|s| !s.trim().is_empty())
        {
            return Some("key");
        }
    }
    if let Some(options) = obj.get("options") {
        return auth_method(options);
    }
    None
}

fn credentials_integrations(items: &mut Vec<Value>, value: &Value) {
    let map = value["providers"]
        .as_object()
        .or_else(|| value["credentials"].as_object())
        .or_else(|| value.as_object());
    let Some(map) = map else {
        return;
    };
    for (id, entry) in map {
        if id.trim().is_empty() || matches!(id.as_str(), "version" | "schema_version") {
            continue;
        }
        if let Some(method) = auth_method(entry) {
            let name = entry["name"]
                .as_str()
                .filter(|s| !s.trim().is_empty())
                .unwrap_or_else(|| friendly_provider(id));
            integration(items, id, name, Some(method));
        }
    }
}

fn providers_integrations(items: &mut Vec<Value>, value: &Value) {
    for section in ["providers", "provider"] {
        if let Some(providers) = value[section].as_object() {
            for (id, provider) in providers {
                if id.trim().is_empty() {
                    continue;
                }
                let method = auth_method(provider);
                let name = provider["name"]
                    .as_str()
                    .filter(|s| !s.trim().is_empty())
                    .unwrap_or_else(|| friendly_provider(id));
                integration(items, id, name, method);
            }
        }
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
    fn projects_deepseek_catalog_without_exposing_secrets() {
        let tmp = tempfile::tempdir().unwrap();
        let home = tmp.path().join("home");
        let dsh_home = tmp.path().join("dsh-home");
        let root = tmp.path().join("work");
        let repo = root.join("repo");
        fs::create_dir_all(&home).unwrap();
        fs::create_dir_all(&repo).unwrap();

        write(
            &dsh_home.join(".credentials.yaml"),
            r#"
deepseek-official:
  apiKey: "sk-super-secret-deepseek-key"
openrouter:
  access_token: "oauth-super-secret-token"
"#,
        );
        write(
            &dsh_home.join("settings.yaml"),
            r#"
providers:
  anthropic:
    name: "Anthropic"
    apiKey: "sk-ant-secret-value"
mcpServers:
  linear:
    command: "npx"
    env:
      LINEAR_API_KEY: "lin-secret-key"
"#,
        );
        write(
            &dsh_home.join("profiles/acp/cordis.patch.yml"),
            r#"
- id: mcp-postgres
  name: '@deepseek-ai/dsh-mcp-client'
  config:
    serverName: postgres
    transport: stdio
    env:
      DATABASE_URL: "postgres://user:db-secret-pass@localhost/db"
- id: dsh-acp
  name: '@cnctem/dsh-acp'
  config:
    token: "cordis-plugin-secret"
- id: disabled-plugin
  name: '@example/disabled'
  disabled: true
"#,
        );
        write(
            &dsh_home.join("skills/deploy/SKILL.md"),
            "---\nname: deploy\ndescription: Deploy service\n---\n",
        );
        write(
            &repo.join(".dsh/skills/review/SKILL.md"),
            "---\nname: review\ndescription: Review diffs\n---\n",
        );

        let entry = Entry {
            host: None,
            id: "deepseek".into(),
            name: "DeepSeek".into(),
            icon: None,
            order: None,
            roots: vec![root.canonicalize().unwrap()],
            skill_dirs: vec![],
        };
        let repo_canon = repo.canonicalize().unwrap();

        let mut integrations = vec![];
        detect_in(
            &entry,
            &home,
            &dsh_home,
            Some(&repo_canon),
            "integration",
            &mut integrations,
            |k| k == "DEEPSEEK_API_KEY",
        );
        let mut mcps = vec![];
        detect_in(
            &entry,
            &home,
            &dsh_home,
            Some(&repo_canon),
            "mcp",
            &mut mcps,
            |_| false,
        );
        let mut skills = vec![];
        detect_in(
            &entry,
            &home,
            &dsh_home,
            Some(&repo_canon),
            "skill",
            &mut skills,
            |_| false,
        );

        let integration_ids: Vec<_> = integrations
            .iter()
            .filter_map(|v| v["id"].as_str())
            .collect();
        assert!(integration_ids.contains(&"deepseek"));
        assert!(integration_ids.contains(&"deepseek-official"));
        assert!(integration_ids.contains(&"openrouter"));
        assert!(integration_ids.contains(&"anthropic"));
        assert!(integration_ids.contains(&"dsh-acp"));
        assert!(!integration_ids.contains(&"disabled-plugin"));

        let mcp_names: Vec<_> = mcps.iter().filter_map(|v| v["name"].as_str()).collect();
        assert!(mcp_names.contains(&"postgres"));
        assert!(mcp_names.contains(&"linear"));

        let skill_ids: Vec<_> = skills.iter().filter_map(|v| v["id"].as_str()).collect();
        assert!(skill_ids.contains(&"deploy"));
        assert!(skill_ids.contains(&"review"));

        let dump = format!(
            "{}{}{}",
            Value::Array(integrations),
            Value::Array(mcps),
            Value::Array(skills)
        );
        for secret in [
            "sk-super-secret-deepseek-key",
            "oauth-super-secret-token",
            "sk-ant-secret-value",
            "lin-secret-key",
            "db-secret-pass",
            "cordis-plugin-secret",
        ] {
            assert!(!dump.contains(secret), "leaked secret {secret}");
        }
    }
}
