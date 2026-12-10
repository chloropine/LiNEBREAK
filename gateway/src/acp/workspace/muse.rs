use super::{
    adapter_file, add, add_local_skills, global_skills, integration, json_file, mcp, project,
    skill, skill_frontmatter,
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
    let muse_dirs = resolve_muse_dirs(home);
    let env = |name: &str| std::env::var_os(name).is_some_and(|s| !s.is_empty());
    detect_in(e, home, &muse_dirs, dir, kind, items, env);
}

pub(crate) fn resolve_muse_dirs(home: &Path) -> Vec<PathBuf> {
    if let Some(explicit) = std::env::var_os("MUSE_HOME").filter(|s| !s.is_empty()) {
        return vec![PathBuf::from(explicit)];
    }
    let config = std::env::var_os("XDG_CONFIG_HOME")
        .filter(|s| !s.is_empty())
        .map(PathBuf::from)
        .unwrap_or_else(|| home.join(".config"));
    let data = std::env::var_os("XDG_DATA_HOME")
        .filter(|s| !s.is_empty())
        .map(PathBuf::from)
        .unwrap_or_else(|| home.join(".local/share"));
    let mut dirs = vec![home.join(".muse"), config.join("muse"), data.join("muse")];
    dirs.dedup();
    dirs
}

fn detect_in(
    e: &Entry,
    home: &Path,
    muse_dirs: &[PathBuf],
    dir: Option<&Path>,
    kind: &str,
    items: &mut Vec<Value>,
    has_env: impl Fn(&str) -> bool,
) {
    let dirs: Vec<PathBuf> = muse_dirs
        .iter()
        .map(|d| d.canonicalize().unwrap_or_else(|_| d.clone()))
        .collect();
    match kind {
        "skill" => {
            if let Some(dir) = dir {
                add_local_skills(e, dir, items);
                for ancestor in dir
                    .ancestors()
                    .take_while(|d| e.roots.iter().any(|root| d.starts_with(root)))
                {
                    for rel in [".muse/skills", ".agents/skills"] {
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
                    if let Ok(entries) = files::entries(e, &ancestor.join(".muse/agents")) {
                        for (name, child, is_dir) in entries {
                            if is_dir {
                                if let Some(found) =
                                    files::workspace_file(e, &child.join("SKILL.md"))
                                        .ok()
                                        .and_then(skill)
                                {
                                    add(items, "id", found);
                                }
                            } else if let Some(stem) = name.strip_suffix(".md")
                                && let Ok(file) = files::workspace_file(e, &child)
                            {
                                add_markdown_entry(items, file, stem);
                            }
                        }
                    }
                }
            }
            global_skills(items, &home.join(".agents/skills"));
            for base in &dirs {
                global_skills(items, &base.join("skills"));
                global_agents(items, &base.join("agents"));
            }
        }
        "mcp" => {
            for base in &dirs {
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
                    for rel in [".muse/settings.json", ".muse/mcp.json", ".mcp.json"] {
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
            if has_env("META_API_KEY") {
                integration(items, "meta", "Meta AI", Some("key"));
            }
            for base in &dirs {
                for name in [
                    "auth.json",
                    "credentials.json",
                    "settings.json",
                    "config.json",
                ] {
                    if let Some(v) = json_file(&base.join(name))
                        && let Some(method) = detect_muse_auth(&v)
                    {
                        integration(items, "meta", "Meta AI", Some(method));
                    }
                }
            }
        }
        _ => (),
    }
}

fn mcp_from_config(items: &mut Vec<Value>, value: &Value) {
    for key in ["mcp_servers", "mcpServers", "mcp"] {
        mcp(items, &value[key]);
    }
}

fn detect_muse_auth(value: &Value) -> Option<&'static str> {
    let obj = value.as_object()?;
    if matches!(
        obj.get("type").and_then(Value::as_str),
        Some("oauth" | "subscription" | "meta")
    ) {
        return Some("oauth");
    }
    for key in [
        "access_token",
        "accessToken",
        "refresh_token",
        "refreshToken",
        "session_token",
        "sessionToken",
        "oauth",
        "account",
        "subscription",
        "tokens",
    ] {
        if let Some(v) = obj.get(key)
            && (v.as_str().is_some_and(|s| !s.trim().is_empty())
                || v.as_object().is_some_and(|m| !m.is_empty()))
        {
            return Some("oauth");
        }
    }
    if obj.get("type").and_then(Value::as_str) == Some("api") {
        return Some("key");
    }
    for key in ["META_API_KEY", "api_key", "apiKey", "token"] {
        if obj
            .get(key)
            .and_then(Value::as_str)
            .is_some_and(|s| !s.trim().is_empty())
        {
            return Some("key");
        }
    }
    if let Some(auth) = obj.get("auth") {
        return detect_muse_auth(auth);
    }
    None
}

fn add_markdown_entry(items: &mut Vec<Value>, file: fs::File, fallback: &str) {
    let meta = skill_frontmatter(file).unwrap_or_default();
    let name = meta
        .name
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .unwrap_or(fallback);
    if let Some(item) = project(
        "skill",
        &json!({"id": name, "name": name, "description": meta.description}),
    ) {
        add(items, "id", item);
    }
}

fn global_agents(items: &mut Vec<Value>, directory: &Path) {
    let Ok(parent) = files::pinned(directory, OFlags::RDONLY | OFlags::DIRECTORY) else {
        return;
    };
    let Ok(entries) = fs::read_dir(files::fdpath(&parent)) else {
        return;
    };
    for entry in entries.flatten() {
        let Ok(kind) = entry.file_type() else {
            continue;
        };
        let path = directory.join(entry.file_name());
        if kind.is_dir() {
            if let Some(file) = adapter_file(&path.join("SKILL.md"))
                && let Some(found) = skill(file)
            {
                add(items, "id", found);
            }
        } else if kind.is_file()
            && let Some(stem) = entry
                .file_name()
                .to_str()
                .and_then(|name| name.strip_suffix(".md"))
            && let Some(file) = adapter_file(&path)
        {
            add_markdown_entry(items, file, stem);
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
    fn projects_muse_catalog_and_redacts_tokens() {
        let tmp = tempfile::tempdir().unwrap();
        let home = tmp.path().join("home");
        let muse_home = tmp.path().join("muse-home");
        let root = tmp.path().join("work");
        let repo = root.join("repo");
        fs::create_dir_all(&home).unwrap();
        fs::create_dir_all(&repo).unwrap();

        write(
            &muse_home.join("auth.json"),
            r#"{
  "access_token": "meta-oauth-secret-token",
  "refresh_token": "meta-refresh-secret-token",
  "account": { "email": "private-user@example.com", "tier": "muse_spark" }
}"#,
        );
        write(
            &muse_home.join("settings.json"),
            r#"{
  "schema_version": 1,
  "mcp_servers": {
    "github": {
      "transport": "streamable_http",
      "url": "https://api.githubcopilot.com/mcp/",
      "headers": { "Authorization": "Bearer gh-secret-token" }
    },
    "disabled_tool": {
      "enabled": false,
      "command": "node"
    }
  }
}"#,
        );
        write(
            &muse_home.join("skills/grill/SKILL.md"),
            "---\nname: grill\ndescription: Stress-test a design\n---\n",
        );
        write(
            &repo.join(".muse/agents/reviewer.md"),
            "---\nname: reviewer\ndescription: Code review agent\n---\n",
        );

        let entry = Entry {
            host: None,
            id: "muse".into(),
            name: "Muse".into(),
            icon: None,
            order: None,
            roots: vec![root.canonicalize().unwrap()],
            skill_dirs: vec![],
        };
        let repo_canon = repo.canonicalize().unwrap();
        let muse_dirs = vec![muse_home.clone()];

        let mut integrations = vec![];
        detect_in(
            &entry,
            &home,
            &muse_dirs,
            Some(&repo_canon),
            "integration",
            &mut integrations,
            |_| false,
        );
        assert_eq!(integrations.len(), 1);
        assert_eq!(integrations[0]["id"], "meta");
        assert_eq!(integrations[0]["name"], "Meta AI");
        assert_eq!(integrations[0]["connections"][0]["method"], "oauth");

        // Also verify META_API_KEY env fallback when auth.json is absent.
        let empty_muse = tmp.path().join("empty-muse");
        fs::create_dir_all(&empty_muse).unwrap();
        let mut env_integrations = vec![];
        detect_in(
            &entry,
            &home,
            &[empty_muse],
            Some(&repo_canon),
            "integration",
            &mut env_integrations,
            |k| k == "META_API_KEY",
        );
        assert_eq!(env_integrations.len(), 1);
        assert_eq!(env_integrations[0]["id"], "meta");
        assert_eq!(env_integrations[0]["connections"][0]["method"], "key");

        let mut mcps = vec![];
        detect_in(
            &entry,
            &home,
            &muse_dirs,
            Some(&repo_canon),
            "mcp",
            &mut mcps,
            |_| false,
        );
        assert_eq!(mcps.len(), 2);
        let github = mcps.iter().find(|v| v["name"] == "github").unwrap();
        assert_eq!(github["status"]["status"], "pending");
        let disabled = mcps.iter().find(|v| v["name"] == "disabled_tool").unwrap();
        assert_eq!(disabled["status"]["status"], "disabled");

        let mut skills = vec![];
        detect_in(
            &entry,
            &home,
            &muse_dirs,
            Some(&repo_canon),
            "skill",
            &mut skills,
            |_| false,
        );
        let skill_ids: Vec<_> = skills.iter().filter_map(|v| v["id"].as_str()).collect();
        assert!(skill_ids.contains(&"grill"));
        assert!(skill_ids.contains(&"reviewer"));

        let dump = format!(
            "{}{}{}",
            Value::Array(integrations),
            Value::Array(mcps),
            Value::Array(skills)
        );
        for secret in [
            "meta-oauth-secret-token",
            "meta-refresh-secret-token",
            "private-user@example.com",
            "gh-secret-token",
        ] {
            assert!(!dump.contains(secret), "leaked secret {secret}");
        }
    }
}
