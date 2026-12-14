<div align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="svg/wordmark-transparent.svg">
    <source media="(prefers-color-scheme: light)" srcset="svg/wordmark-dark.svg">
    <img alt="LiNEBREAK" src="svg/wordmark-dark.svg" width="480">
  </picture>

  <p><strong>The Android meta-harness you've been waiting for.</strong></p>

  <a href="https://github.com/chloropine/LiNEBREAK/actions/workflows/ci.yml"><img alt="CI" src="https://github.com/chloropine/LiNEBREAK/actions/workflows/ci.yml/badge.svg"></a>
  <a href="https://github.com/chloropine/LiNEBREAK/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/chloropine/LiNEBREAK"></a>
  <a href="LICENSE"><img alt="MIT license" src="https://img.shields.io/badge/license-MIT-242424"></a>
  <a href="https://linebreak.cc"><img alt="Website" src="https://img.shields.io/badge/website-linebreak.cc-242424"></a>
  <a href="https://www.reddit.com/r/LiNEB/"><img alt="Community" src="https://img.shields.io/badge/community-r%2FLiNEB-242424"></a>
</div>

Start a coding session on Linux and pick it up on Android. A Rust gateway on your Linux machine connects to OpenCode, Google AntiGravity, Codex, Claude, DeepSeek, or Muse over ACP, and every session stays on your machines.

On your phone, you can follow the live transcript and answer permission requests and forms. Catch Up collects what needs your attention across connected machines and harnesses, and an optional push relay sends end-to-end encrypted alerts.

## Screenshots

<table align="center">
  <tr>
    <td align="center"><img src="web/public/screenshots/01-pair.webp" width="220" alt="Pair with your computer"><br><strong>Pair with your computer</strong></td>
    <td align="center"><img src="web/public/screenshots/02-harnesses.webp" width="220" alt="Switch harnesses and machines"><br><strong>Switch harnesses &amp; machines</strong></td>
    <td align="center"><img src="web/public/screenshots/03-session-details.webp" width="220" alt="Session controls and context"><br><strong>Session controls &amp; context</strong></td>
  </tr>
  <tr>
    <td align="center"><img src="web/public/screenshots/04-models.webp" width="220" alt="Model and effort picker"><br><strong>Model &amp; effort picker</strong></td>
    <td align="center"><img src="web/public/screenshots/05-code-viewer.webp" width="220" alt="File and code viewer"><br><strong>File &amp; code viewer</strong></td>
    <td align="center"><img src="web/public/screenshots/06-catch-up.webp" width="220" alt="Cross-harness Catch Up"><br><strong>Cross-harness Catch Up</strong></td>
  </tr>
</table>

## Install the Linux CLI

You'll need Linux on x86_64 or aarch64 and a phone running Android 13 or later. The installer uses `curl`, `tar`, and either `sha256sum` or `shasum`; the service commands need systemd's user manager.

```sh
curl -fsSL https://linebreak.cc/install.sh | sh
```

The installer verifies the release checksum and puts `linebreak` in `~/.local/bin`. Add that directory to `PATH` if needed.

### Uninstall

Uninstall removes the binary and user service. Your configuration and data stay in `~/.linebreak`.

```sh
curl -fsSL https://linebreak.cc/install.sh | sh -s -- --uninstall
```

## Harness prerequisites

Install and sign in to the harnesses you want to use, and put each ACP executable on `PATH` so the gateway can find and start it. The gateway skips executables that are not installed. Use `workspace_roots` to choose which directories your phone can browse.

| Harness ID | ACP command | Installation |
| --- | --- | --- |
| OpenCode · `opencode` | `opencode acp` | Built into the [OpenCode CLI](https://opencode.ai/docs/cli/acp/). |
| Google AntiGravity · `antigravity` | `agy acp` | Built into the [AntiGravity CLI](https://antigravity.google/docs/cli/acp). |
| Codex · `codex` | `codex-acp` | `npm install -g @agentclientprotocol/codex-acp` or a [standalone release](https://github.com/agentclientprotocol/codex-acp/releases). |
| Claude · `claude` | `claude-agent-acp` | `npm install -g @agentclientprotocol/claude-agent-acp` or a [standalone Linux release](https://github.com/agentclientprotocol/claude-agent-acp/releases). |
| DeepSeek · `deepseek` | `deepseek-harness-acp` or `dsh --profile acp` | Install [DeepSeek Harness](https://github.com/deepseek-ai/dsh) (`dsh`) and optionally `@cnctem/dsh-acp` (`deepseek-harness-acp`). The gateway prefers `deepseek-harness-acp` and falls back to `dsh --profile acp`. |
| Muse · `muse` | `muse-acp` | Install Meta's [Muse Code CLI](https://dev.meta.ai) (`muse`) and [@brokkai/muse-acp](https://github.com/brokkai/muse-acp) (`muse-acp`). Both binaries must be on `PATH` for auto-detection. |

## Gateway configuration

Save this example to `~/.linebreak/config.toml` and replace `/home/alex/projects` with a directory that exists on your machine. The gateway serves HTTP at `listen`, so put it behind a local HTTPS proxy that forwards requests and streams SSE without buffering, or reach it over an encrypted private network. Replace `http://gateway.home.arpa` in `urls` with the origin your phone uses.

```toml
[server]
listen = "127.0.0.1:4097"
urls = ["http://gateway.home.arpa"]
workspace_roots = ["/home/alex/projects"]

[auth.basic]
username = "alex"
password_env = "LINEBREAK_BASIC_PASSWORD"

# Push notifications for Android (keep https://relay.linebreak.cc unless hosting your own relay)
[push]
relay_origin = "https://relay.linebreak.cc"
```

Put your password or token in `~/.linebreak/env` as `KEY=value`, with file mode `600`. For a new setup, this creates the file with a Basic auth password from OpenSSL.

```sh
install -d -m 700 "$HOME/.linebreak"
(
  umask 077
  set -C
  printf 'LINEBREAK_BASIC_PASSWORD=%s\n' "$(openssl rand -hex 32)" > "$HOME/.linebreak/env"
)
```

The user service reads `~/.linebreak/env`. If you run `linebreak serve` in the foreground, export the variable in that shell.

| Key | What it controls |
| --- | --- |
| `server.listen` | Numeric IP and port to bind. Defaults to `127.0.0.1:4096`. |
| `server.urls` | HTTP or HTTPS origins sent in pairing links, without credentials, paths, queries, or fragments. A concrete nonzero listen address supplies the default HTTP origin. Set this explicitly for a wildcard bind or reverse proxy. |
| `server.workspace_roots` | Existing directories inherited by harnesses without a per-harness override. Relative paths resolve from the config file's directory. |
| `server.default_harness` | Fallback harness ID for a request without a harness header. With one installed harness, its ID is the default when you leave this unset. |
| `server.data_dir` | Gateway data directory, default `~/.linebreak`. Relative paths resolve from the config file's directory. |
| `server.upload_dir` | Physical directory for temporary uploads. Set an absolute path to override `/tmp/linebreak/uploads`. |
| `auth.basic.username` and `auth.basic.password_env` | Basic auth username and the name of the environment variable holding its password, such as `LINEBREAK_BASIC_PASSWORD`. |
| `auth.bearer.token_env` | Name of the environment variable holding the Bearer token, such as `LINEBREAK_BEARER_TOKEN`. You can use it alongside Basic auth or instead of it. |
| `push.relay_origin` | HTTPS push relay origin used to send end-to-end encrypted notifications to Android. Leave it set to `https://relay.linebreak.cc` unless you host your own relay, or remove `[push]` to disable push notifications. |
| `harnesses.<id>.command` and `args` | Executable and its arguments. Bare commands resolve on `PATH`. Paths containing a slash resolve from the config file's directory when relative. Built-in IDs (`opencode`, `antigravity`, `codex`, `claude`, `deepseek`, `muse`) use the ACP commands above by default and can be overridden with `[harnesses.<id>]`. |
| `harnesses.<id>.workspace_roots` | Replaces the shared workspace list for this harness. Set `[]` to expose zero roots. |
| `harnesses.<id>.scanner` | Optional read-only fallback for session discovery. Set `format` to `json_index` or `codex_rollout` and supply a `path` under an allowed root. Relative scanner paths resolve from each workspace root. |
| `harnesses.<id>.skill_dirs` | Additional directories containing skill folders with `SKILL.md` files. Relative paths resolve from the selected workspace directory and stay within the allowed roots. |
| `harnesses.<id>.display_order`, `name`, and `icon` | Sort priority (smaller values come first), display label, and the icon string returned in the harness catalog. |

Run the config check, then install and start the service.

```sh
linebreak config check
linebreak service install && linebreak service start
```

`config check` validates the TOML, advertised origins, and harness registry configuration. When the gateway starts, it checks for a usable Basic password, Bearer token, or paired credential. Install the systemd user unit from a shell that can find your adapters, since the unit saves that shell's `PATH`.

After editing the TOML, run `linebreak config check && linebreak service reload`. Restart the service if you change the listen address, data directory, or environment file.

To manage the gateway from Android, set `LINEBREAK_REMOTE_CONTROL=1` in `~/.linebreak/env` on the Linux host and restart the service after any active sessions finish. Connect over HTTPS or an encrypted private network with the gateway's configured operator credentials. The credentials issued by pairing have session access. The server screen's **Control** drawer can edit the active config, reload it, or restart or stop the systemd user service. After stopping it, run `linebreak service start` on the Linux host to reconnect.

See the [checked-in configuration example](gateway/config.example.toml) for a loopback setup and [Architecture](ARCHITECTURE.md#authentication-and-boundaries) for the trust boundaries.

## Install Android and pair

Download `LiNEBREAK-<version>.apk` from [GitHub Releases](https://github.com/chloropine/LiNEBREAK/releases/latest) and install it. With the gateway running, generate a pairing link.

```sh
linebreak pair
```

Scan the QR code in LiNEBREAK or open the printed `https://linebreak.cc/pair#…` link on your phone. The link works once and expires in five minutes by default. Keep it private until you use it or it expires.

For push alerts, enable the relay in your gateway configuration. On Android, open **Settings → Notifications**, turn on the switch, and allow notifications when Android prompts you.

## Updating

On Linux, `linebreak update` downloads the latest public GitHub release for your architecture and verifies the SHA-256 checksum before replacing the binary atomically. It restarts `linebreak.service` if the service is running.

```sh
linebreak update
linebreak update --check
linebreak update --no-restart
```

`--check` compares the installed and latest versions without downloading the archive. If an agent is still working, use `--no-restart` and restart the service when the session is done. If your CLI predates `update`, use the installer to pick up a release that includes it.

On Android, download the latest `LiNEBREAK-<version>.apk` from [GitHub Releases](https://github.com/chloropine/LiNEBREAK/releases/latest) and install it over your existing release build. Android matches builds by the release signing key, so your settings and paired servers stay intact.

## Everyday CLI

| Command | Use it to |
| --- | --- |
| `linebreak serve` | Run the gateway in the foreground. |
| `linebreak pair` | Print a pairing link and QR code. Use `--name`, `--ttl`, or `--no-qr` to customize it. |
| `linebreak status` / `linebreak harnesses` | Check the running gateway or list adapter readiness and capabilities. |
| `linebreak update` | Install the latest release. Use `--check` to check only, `--no-restart` to defer the service restart, or `--force` to reinstall. |
| `linebreak service install` / `linebreak service uninstall` | Write and enable the Linux user unit, or stop and remove it. |
| `linebreak service start` / `stop` / `restart` / `reload` | Control the user service. |
| `linebreak service enable` / `disable` | Toggle autostart. |
| `linebreak service status` / `linebreak service logs -n 30` | Inspect service health and recent journal entries. Use `logs -f` to follow. |
| `linebreak config check` | Check the configuration file before starting or reloading the gateway. |
| `linebreak version` | Show the version, build target, and protocol. |
| `linebreak help <cmd>` | Show command options. Run `linebreak help` for the full list and global flags such as `--config` and `--json`. |

## Building from source

Build the gateway with Rust and Cargo. For Android, use JDK 17 and Android SDK 37.1. The Wrangler dry runs check how the relay and website are packaged.

```sh
(cd gateway && cargo build --release --locked)
(cd android && ./gradlew assembleDebug)
(cd relay && npx wrangler deploy --dry-run)
(cd web && npx wrangler deploy --dry-run)
```

See [Contributing](CONTRIBUTING.md) for local checks, [Architecture](ARCHITECTURE.md) for implementation, [Agent instructions](AGENTS.md) for coding conventions, and the [Security policy](SECURITY.md) for private reporting.

## Credits

LiNEBREAK builds on the original Android client and V2 wire contract from [OpenCode](https://opencode.ai). Thanks to the [ACP community](https://agentclientprotocol.com) for the protocol and adapters that let one client work with several harnesses.
