use crate::{
    config::{self, Config},
    tui::{self, Card, Output, Tone, indicator},
};
use anyhow::{Context, Result, bail};
use reqwest::{Client, RequestBuilder, StatusCode};
use serde::{Deserialize, Serialize, de::DeserializeOwned};
use serde_json::json;
use std::{
    env, fs,
    net::{Ipv4Addr, Ipv6Addr, SocketAddr},
    path::Path,
    sync::LazyLock,
    time::Duration,
};

pub struct LocalGateway {
    client: Client,
    credentials: Vec<Credential>,
    pub listen: SocketAddr,
    pub urls: Vec<String>,
    origin: String,
}

#[derive(Debug)]
pub struct Unreachable(String);

impl std::fmt::Display for Unreachable {
    fn fmt(&self, fmt: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(fmt, "Could not reach the gateway at {}", self.0)
    }
}

impl std::error::Error for Unreachable {}

enum Credential {
    Basic(String, String),
    Bearer(String),
}

impl Credential {
    fn apply(&self, req: RequestBuilder) -> RequestBuilder {
        match self {
            Self::Basic(username, password) => req.basic_auth(username, Some(password)),
            Self::Bearer(token) => req.bearer_auth(token),
        }
    }
}

#[derive(Serialize, Deserialize)]
pub struct Info {
    pub version: String,
    pub pid: u32,
    #[serde(default)]
    pub urls: Vec<String>,
}

#[derive(Serialize, Deserialize)]
pub struct Harness {
    id: String,
    name: String,
    status: String,
    capabilities: Vec<String>,
}

impl LocalGateway {
    pub fn from_config(path: &Path) -> Result<Self> {
        let config = Config::load(path)?;
        let listen = config.server.listen;
        let mut address = listen;
        if address.ip().is_unspecified() {
            address.set_ip(if address.is_ipv4() {
                Ipv4Addr::LOCALHOST.into()
            } else {
                Ipv6Addr::LOCALHOST.into()
            });
        }
        let env_source = config::default_config()
            .ok()
            .and_then(|path| fs::read_to_string(path.with_file_name("env")).ok())
            .unwrap_or_default();
        let secret = |name: &str| {
            env::var(name)
                .ok()
                .filter(|s| !s.is_empty())
                .or_else(|| environment_value(&env_source, name).filter(|s| !s.is_empty()))
        };
        let mut credentials = Vec::new();
        if let Some(b) = config.auth.bearer
            && let Some(token) = secret(&b.token_env)
        {
            credentials.push(Credential::Bearer(token));
        }
        if let Some(b) = config.auth.basic
            && let Some(password) = secret(&b.password_env)
        {
            credentials.push(Credential::Basic(b.username, password));
        }
        let client = Client::builder()
            .no_proxy()
            .redirect(reqwest::redirect::Policy::none())
            // Match the connection health timeout in the V2 client contract.
            .timeout(Duration::from_secs(4))
            .build()
            .context("could not initialize the local gateway HTTP client")?;
        Ok(Self {
            client,
            credentials,
            listen,
            urls: config.server.urls,
            origin: format!("http://{address}"),
        })
    }

    async fn get<T: DeserializeOwned>(&self, path: &str) -> Result<T> {
        if self.listen.port() == 0 {
            bail!(
                "The config uses a dynamic listen port. Set server.listen to a fixed address for CLI probes."
            );
        }
        for credential in self
            .credentials
            .iter()
            .map(Some)
            .chain(self.credentials.is_empty().then_some(None))
        {
            let req = self.client.get(format!("{}{path}", self.origin));
            let req = match credential {
                Some(c) => c.apply(req),
                None => req,
            };
            let response = req
                .send()
                .await
                .map_err(|_| Unreachable(self.origin.clone()))?;
            if response.status() == StatusCode::UNAUTHORIZED {
                continue;
            }
            if !response.status().is_success() {
                bail!(
                    "Gateway {path} returned HTTP {}",
                    response.status().as_u16()
                );
            }
            return response
                .json()
                .await
                .map_err(|_| anyhow::anyhow!("Invalid gateway response from {path}"));
        }
        bail!(
            "Gateway rejected CLI authentication. Set the configured Basic or Bearer variable in the shell or ~/.linebreak/env."
        );
    }

    pub async fn info(&self) -> Result<Info> {
        self.get("/api/info").await
    }

    pub async fn harnesses(&self) -> Result<Vec<Harness>> {
        #[derive(Deserialize)]
        struct Registry {
            data: Vec<Harness>,
        }
        Ok(self.get::<Registry>("/api/harnesses").await?.data)
    }

    pub fn add_info(&self, card: &mut Card, info: Option<&Info>) {
        card.field("Listen", format!("http://{}", self.listen), Tone::Cyan);
        if let Some(info) = info {
            card.field("Version", tui::clean(&info.version), Tone::Plain);
        }
        let urls = info.map_or(&self.urls, |info| &info.urls);
        for (i, url) in urls.iter().enumerate() {
            card.field(
                if i == 0 { "Advertised" } else { "" },
                tui::clean(url),
                Tone::Cyan,
            );
        }
    }
}

fn environment_value(source: &str, name: &str) -> Option<String> {
    // Read systemd EnvironmentFile assignments without executing them or changing process env.
    static ASSIGNMENT: LazyLock<regex::Regex> = LazyLock::new(|| {
        regex::Regex::new(r#"(?m)^[ \t]*([A-Za-z_][A-Za-z0-9_]*)[ \t]*=[ \t]*(?:'([^']*)'|"((?:\\[\s\S]|[^"\\])*)"|((?:\\[\s\S]|[^\r\n\\])*))[ \t]*\r?$"#).unwrap()
    });
    let entry = ASSIGNMENT
        .captures_iter(source)
        .filter(|m| &m[1] == name)
        .last()?;
    if let Some(quoted) = entry.get(2) {
        return Some(quoted.as_str().to_owned());
    }
    let quoted = entry.get(3);
    let value = quoted.map_or_else(|| entry[4].trim_end_matches([' ', '\t']), |m| m.as_str());
    let mut chars = value.chars();
    let mut result = String::new();
    while let Some(c) = chars.next() {
        if c != '\\' {
            result.push(c);
        } else if let Some(c) = chars.next()
            && c != '\n'
        {
            if quoted.is_some() && !matches!(c, '"' | '\\' | '$' | '`') {
                result.push('\\');
            }
            result.push(c);
        }
    }
    Some(result)
}

pub fn add_harnesses(card: &mut Card, harnesses: &[Harness]) {
    card.section("Harnesses");
    if harnesses.is_empty() {
        card.line("○ None detected", Tone::Dim);
    }
    for h in harnesses {
        let (tone, label) = match h.status.as_str() {
            "ready" => (Tone::Green, "Ready"),
            "auth_required" => (Tone::Amber, "Auth required"),
            "unavailable" => (Tone::Red, "Unavailable"),
            _ => (Tone::Dim, "Unknown"),
        };
        card.field(
            tui::clean(&h.name),
            format!("{} {label}", indicator(tone)),
            tone,
        );
    }
}

pub async fn show(path: std::path::PathBuf, registry_only: bool, out: &Output) -> Result<u8> {
    let gateway = LocalGateway::from_config(&path)?;
    if registry_only {
        let harnesses = gateway.harnesses().await?;
        let mut card = Card::new("LiNEBREAK harnesses");
        add_harnesses(&mut card, &harnesses);
        out.result(&json!({"data": harnesses}), &card)?;
    } else {
        let info = gateway.info().await?;
        let harnesses = gateway.harnesses().await?;
        let mut card = Card::new("LiNEBREAK gateway");
        card.field("Status", "● Running", Tone::Green);
        card.field("PID", info.pid.to_string(), Tone::Plain);
        gateway.add_info(&mut card, Some(&info));
        add_harnesses(&mut card, &harnesses);
        out.result(&json!({"status":"running","listen":gateway.listen.to_string(),"info":info,"harnesses":harnesses}), &card)?;
    }
    Ok(0)
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn reads_environment_file_values_without_expansion() {
        let data = "  # comment\nTOKEN=old\nTOKEN=\"abc\\\"xyz\\n$HOME\"\nPASSWORD='foo\nbar'\nOTHER=one\\\ntwo\\ three  \n";
        assert_eq!(
            environment_value(data, "TOKEN").as_deref(),
            Some("abc\"xyz\\n$HOME")
        );
        assert_eq!(
            environment_value(data, "PASSWORD").as_deref(),
            Some("foo\nbar")
        );
        assert_eq!(
            environment_value(data, "OTHER").as_deref(),
            Some("onetwo three")
        );
        assert!(environment_value(data, "MISSING").is_none());
    }
}
