# LiNEBREAK architecture

[README](README.md) covers installation and configuration. This document maps the running system and the code behind it.

```mermaid
flowchart LR
    Owner["Linux operator"] -->|"opens CLI pairing link or QR"| Web
    Web["web/ · linebreak.cc<br/>Cloudflare Workers Static Assets"] -->|"Android App Link or linebreak://pair"| Android
    Android["android/ · cc.linebreak.app"] <-->|"V2 HTTP and SSE"| Gateway
    Gateway["gateway/ · Rust, Tokio, Axum"] <-->|"local durable state"| DB[("SQLite")]
    Gateway <-->|"ACP v1 JSON-RPC over stdio"| ACP["Local ACP workers"]
    Android -->|"registers FCM token and device ref"| Relay
    Gateway -->|"encrypted notification envelope"| Relay
    Relay["relay/ · relay.linebreak.cc<br/>Cloudflare Worker and KV"] -->|"FCM HTTP v1"| FCM["Firebase Cloud Messaging"]
    FCM -->|"encrypted notification envelope"| Android
```

## Repository layout

| Path | Responsibility |
| --- | --- |
| [gateway/](gateway/) | Linux CLI and user service, HTTP/SSE server, ACP workers, SQLite migrations, and integration tests. |
| [android/](android/) | Kotlin and Compose client, shared design system, V2 transport, and Android integrations. |
| [relay/](relay/) | Worker for registering notification callbacks and forwarding encrypted envelopes to FCM. |
| [web/](web/) | Static landing page, pairing handoff, App Links statement, and Linux installer. |
| [scripts/](scripts/) | Shared version bump utility. Android-specific tooling lives in [android/scripts/](android/scripts/). |
| [.github/workflows/](.github/workflows/) | CI checks, GitHub Release packaging, and Cloudflare deployments. |

## Gateway

### Runtime and durable state

[The entry point](gateway/src/main.rs) reads the configuration, initializes SQLite, probes the ACP registry, and starts an Axum listener on Tokio. The user unit runs the foreground server and uses SIGHUP to reload configuration. [Service status and logs](gateway/src/service.rs) parse systemd and journal state into LiNEBREAK output.

[Store initialization](gateway/src/store.rs) opens `linebreak.sqlite3` with WAL journaling and foreign keys enabled. A file lock limits each data directory to one serving process. Schema changes run in a transaction.

| Migration | Tables and changes |
| --- | --- |
| [001_core.sql](gateway/migrations/001_core.sql) | `credentials`, `pairing`, and `secrets` for credentials and local keys. `harnesses`, `projects`, `sessions`, `messages`, and `parts` for the session view. |
| [002_acp.sql](gateway/migrations/002_acp.sql) | Native session and message identifiers, replay state, negotiated capabilities, `admissions`, and native deletion `tombstones`. |
| [003_interactive.sql](gateway/migrations/003_interactive.sql) | `requests`, `inbox`, `devices`, `mutes`, `alerts`, `uploads`, and `media`. |
| [004_catalogs.sql](gateway/migrations/004_catalogs.sql) | `location_catalogs` keyed by harness, directory, and catalog kind. |
| [005_projects.sql](gateway/migrations/005_projects.sql) and [006_deleted_project_sessions.sql](gateway/migrations/006_deleted_project_sessions.sql) | `project_tombstones`, gateway-created session tracking, and `deleted_project_sessions`. |

The store also performs catalog, model variant, and attachment backfills in Rust. It writes notification intents in the same commit as the changes that caused them. After commit, it wakes the outbox and broadcasts the corresponding events.

### Release distribution and updates

The [release workflow](.github/workflows/release.yml) checks the tag against [VERSION](VERSION), then publishes a signed Android APK and Linux archives. The Linux assets are named `linebreak-linux-<arch>.tar.gz` for `x86_64` and `aarch64`. Each contains a top-level `linebreak` executable. The APK and both archives have matching `.sha256` files. The [Linux installer](web/public/install.sh) uses these archives and checksums.

The [CLI updater](gateway/src/update.rs) queries the public GitHub Releases API without credentials and compares the tag with its compiled version using SemVer precedence. It pins asset downloads to that tag and verifies the checksum before extracting the executable. It stages the replacement in the resolved executable's directory, checks it with `version --json`, and renames it over the original. The updater uses the existing systemd control and readiness checks when it restarts an active user unit. See [Updating](README.md#updating) for commands.

### V2 HTTP and SSE

[The router](gateway/src/http.rs) shares one wire contract with the [Android transport](android/server/src/main/kotlin/cc/linebreak/server/live/). The `X-LiNEBREAK-Harness` header selects an entry for scoped requests. A configured default or a sole installed harness can resolve an omitted header. Location queries use `location[directory]`. `X-LiNEBREAK-Op`, `X-LiNEBREAK-Req`, and `X-LiNEBREAK-Attempt` carry correlation values. The client can advertise `experimental-media-uri` in `X-LiNEBREAK-Capabilities`.

| Family | Active routes |
| --- | --- |
| Gateway identity and events | `GET /api/info`, `GET /api/harnesses`, `GET /api/event` |
| Pairing | `GET /auth/connect/{code}` |
| Harness catalogs | GET `/api/agent`, `/api/model`, `/api/model/default`, `/api/command`, `/api/skill`, `/api/mcp`, and `/api/integration`. POST `/api/experimental/mcp/{name}/connect` or `/api/experimental/mcp/{name}/disconnect` when the adapter advertises that operation. |
| Projects and sessions | `GET/POST /api/project`, `DELETE /api/project/{projectID}`, `GET/POST /api/session`, `GET /api/session/active`, and `GET/PATCH/DELETE /api/session/{sid}` |
| Session work | GET `/api/session/{sid}/message` and `/api/session/{sid}/message/{mid}`. POST operations under `/api/session/{sid}` cover `prompt`, `command`, `agent`, `model`, `interrupt`, and `view`. |
| Inbox and interactive requests | `GET /api/session/{sid}/inbox` and `PATCH/DELETE /api/session/{sid}/inbox/{id}`. `GET /api/permission/request` and `GET /api/form` list requests. Replies are posted to `/api/session/{sid}/permission/{id}/reply` and `/api/session/{sid}/form/{id}/reply`. GET or DELETE the form detail route for lookup or cancellation. |
| Files and media | `GET /api/fs/list`, `/api/fs/find`, and `/api/fs/read/{*path}`. `POST /api/experimental/fs/write` accepts uploads. `GET /api/experimental/media/{hash}` retrieves stored media. |
| Gateway control | `GET/POST /api/control` reads service capabilities and requests reload, restart, or stop. `GET/PUT /api/control/config` reads and validates a revision-checked edit of the gateway's active TOML file. |
| Push registration | `GET /api/experimental/push` and `PUT/DELETE /api/experimental/push/device/{id}`. `PUT/DELETE /api/experimental/push/device/{id}/session/{sid}` manages harness-scoped session mutes. |

The gateway-wide SSE stream opens with `{"type":"server.connected"}` and sends an SSE comment heartbeat every 15 seconds. Subsequent JSON events use a `type` discriminator and a `data` object. Session events carry `harnessID` and `sessionID`. The client routes events by harness, including sessions outside the selected harness.

| Event family | Examples |
| --- | --- |
| Catalog and project | `agent.updated`, `model.updated`, `project.updated`, `project.deleted` |
| Session and run lifecycle | `session.created`, `session.viewed`, `session.execution.started`, `session.execution.succeeded`, `session.execution.failed`, `session.execution.interrupted` |
| Transcript | `session.message.content.updated`, `session.step.started`, `session.text.delta`, `session.reasoning.delta`, `session.tool.called`, `session.tool.success` |
| Inbox and approvals | `session.inbox.enqueued`, `session.inbox.delivered`, `permission.asked`, `permission.replied`, `form.created`, `form.replied`, `form.cancelled` |

SSE broadcasts live changes. On reconnect, Android uses REST snapshots to reconcile current state. Subscriber lag ends the stream so the client can reconnect and refresh.

### ACP workers and session discovery

[ACP orchestration](gateway/src/acp/mod.rs) selects and probes executable adapters for built-in harnesses (`opencode`, `antigravity`, `claude`, `codex`, `deepseek`, `muse`) as well as configured overrides. `deepseek` prefers `deepseek-harness-acp` on `PATH` with a fallback to `dsh --profile acp`, and `muse` requires both `muse-acp` and the `muse` CLI on `PATH` before registering. [The transport](gateway/src/acp/transport.rs) starts local subprocesses, negotiates ACP v1, and exchanges newline-delimited JSON-RPC 2.0 over stdin and stdout. It tracks calls by worker generation and RPC ID, with a separate path for notifications and adapter-initiated requests. Gateway auth variables are removed before spawning adapters, and stderr is drained with content redacted.

Discovery uses paged `session/list` when the adapter advertises it. An operator can add a read-only [scanner](gateway/src/acp/scanner.rs) for a JSON index or Codex rollout files when listing is unavailable, and `deepseek` (`$DSH_HOME`, default `~/.dsh`) and `muse` (`$MUSE_HOME`, default `~/.muse` or XDG data dirs) also provide read-only local session fallbacks scoped to canonical `workspace_roots`. Read-only [workspace catalog projectors](gateway/src/acp/workspace.rs) inspect local skills, MCP entries, plugins, and coarse auth/provider state (never exposing raw keys or tokens) for Claude, Codex, OpenCode, AntiGravity, DeepSeek, and Muse. The gateway checks discovered working directories against canonical roots and keeps native IDs mapped to local session IDs. It uses `session/load` or `session/resume` as capabilities allow and projects history into stored messages. Gateway tombstones prevent deleted native sessions from returning during discovery. A busy Codex writer can still expose authorized history as read-only.

[Projection](gateway/src/acp/projection.rs) maps streaming ACP updates to transcript state and V2 events. The [durable inbox](gateway/src/inbox.rs) records queued and steering input, with delivery chosen from the session state and the adapter's capabilities. [Interactive settlement](gateway/src/acp/bridge/mod.rs) persists permission and form requests while an in-memory waiter holds the matching ACP call open. A scoped phone reply settles the request and resolves the call. Worker generation changes and startup recovery settle stale pending requests.

## Android

[Gradle settings](android/settings.gradle.kts) define the modules. [build-logic](android/build-logic/) provides the convention plugins.

| Module | Responsibility |
| --- | --- |
| [app](android/app/) | Application lifecycle, navigation, pairing entry points, and startup maintenance. |
| [core](android/core/) | Compose tokens, shared state and persistence, logging, and downloads. |
| [server](android/server/) | V2 models and HTTP/SSE transport, retries, and cached server reads. |
| [devtools](android/devtools/) | Developer diagnostics and tuning. |
| [feature/](android/feature/) | `drawer` for server and harness selection and Catch Up. `session`, `composer`, and `transcript` for agent turns. `media` for files and previews, `settings` for preferences, and `system` for notifications, widgets, and Android intents. |

Android types and themes use the `LiNEBREAK` casing. Shared credential storage uses the Android Keystore alias `linebreak-keychain-v1`. Push key material is wrapped under `linebreak-notification-keys-v2`. [Credential storage](android/core/src/main/kotlin/cc/linebreak/core/sharing/LiveSharedBytes.kt) and [notification key storage](android/feature/system/src/main/kotlin/cc/linebreak/feature/system/notifications/NotificationKeyStore.kt) own those formats.

`filesDir` holds persistent state, including composer drafts and transcript snapshots under `support`. `cacheDir` holds temporary previews, rendered media, and share staging. [LiNEBREAKCachePruner](android/core/src/main/kotlin/cc/linebreak/core/files/LiNEBREAKCachePruner.kt) prunes the app-owned preview entries at startup using a 7-day age limit and a 150 MiB least-recently-used budget. Staging files have a 24-hour age limit. Manual downloads stream directly to the selected document tree or Android Downloads via [Downloads](android/core/src/main/kotlin/cc/linebreak/core/downloads/Downloads.kt), with preview caching kept separate.

The [file viewer](android/feature/media/src/main/kotlin/cc/linebreak/feature/media/FullscreenViewer.kt) draws its background edge to edge and applies system-bar and cutout insets to the shared document viewport. Text, Markdown, PDF, and download states use that viewport.

[Composer dictation](android/feature/composer/src/main/kotlin/cc/linebreak/feature/composer/DictationClient.kt) buffers microphone audio while the Android speech recognizer starts. It prefers the default system recognizer when online and uses an available on-device recognizer when offline. The UI signals readiness only after `onReadyForSpeech()`. The [dictation stream](android/feature/composer/src/main/kotlin/cc/linebreak/feature/composer/LiveDictation.kt) replaces revised partial text and reconciles final results before they reach the composer.

[LiNEBREAKApplication](android/app/src/main/kotlin/cc/linebreak/app/LiNEBREAKApplication.kt) sets process-wide Compose workarounds at startup, disabling Foundation cross-text mouse selection and Material3's strict anchored-draggable offset check. Partial-detent sheets such as [ProjectPickerSheet](android/feature/session/src/main/kotlin/cc/linebreak/feature/session/DraftProjects.kt), [RequestReviewSheet](android/feature/composer/src/main/kotlin/cc/linebreak/feature/composer/RequestReviewView.kt), [ModelPickerDetentsSheet](android/feature/composer/src/main/kotlin/cc/linebreak/feature/composer/modelpicker/ModelPickerDetentsSheet.kt), [ShellOutputView](android/feature/session/src/main/kotlin/cc/linebreak/feature/session/ShellOutputView.kt), and [ServerDetailsTrays](android/feature/settings/src/main/kotlin/cc/linebreak/feature/settings/serverdetails/ServerDetailsTrays.kt) use `rememberBottomSheetState` with explicit `enabledValues` so IME height changes keep the `PartiallyExpanded` anchor intact. In General settings ([SharedKeys](android/core/src/main/kotlin/cc/linebreak/core/sharing/SharedKeys.kt)), the in-app browser (`experimental-in-app-browser`) defaults to on.

## Push delivery

Android's [notification permission flow](android/feature/system/src/main/kotlin/cc/linebreak/feature/system/notifications/SessionNotifications.kt) keeps the Settings switch eligible to prompt on a fresh install and after a dismissal or retryable denial. The app offers a link to Android Settings after a permanent denial or a revoked grant. [Permission history stays on the device](android/app/src/main/res/xml/data_extraction_rules.xml).

Android registers its FCM token and device ref at `POST /v2/register` on `relay.linebreak.cc`. The [relay worker](relay/src/worker.mjs) stores the mapping in `PUSH_TOKENS` KV and returns an expiring callback URL. The phone registers that URL and its public key with the authenticated gateway, which returns its public key.

[The push outbox](gateway/src/push.rs) reads durable `alerts`, honors device settings and per-session mutes, and sends encrypted envelopes to the configured HTTPS relay origin. It retries transport failures, rate limits, and server errors until the device registration expires. A 404 or 410 retires the device registration.

At `POST /v2/notify/{token}`, the worker validates the ref and box against the registration. [FCM dispatch](relay/src/fcm.mjs) signs an RS256 OAuth2 JWT with Web Crypto, then sends the envelope through FCM HTTP v1. Both upstream fetches use `redirect: "manual"`. The gateway likewise disables redirects for relay callbacks.

Gateway and phone derive a key using P-256 ECDH and HKDF-SHA256. HKDF uses the UTF-8 device ref as salt and `LiNEBREAK mobile notifications v2` as info. AES-256-GCM authenticates `LiNEBREAK mobile notifications v2:<ref>` as associated data. A box contains a 12-byte nonce, the ciphertext, and a 16-byte tag, capped at 2700 bytes before base64 encoding. The relay and FCM receive the outer `{v, ref, box}` envelope. The phone [decrypts the notification](android/feature/system/src/main/kotlin/cc/linebreak/feature/system/notifications/NotificationCrypto.kt).

## Website and pairing

[Wrangler configuration](web/wrangler.jsonc) serves `web/public/` as Cloudflare Workers Static Assets with no build step. The landing, pairing, and 404 pages share [styles.css](web/public/styles.css), matching Android's default Light and Dark palettes with self-hosted Inter and OpenMono fonts, [theme.js](web/public/theme.js), [copy.js](web/public/copy.js), six Android screenshots in [screenshots/](web/public/screenshots/), and six monochrome harness SVGs in [harnesses/](web/public/harnesses/). The [installer](web/public/install.sh) downloads and checks the Linux release archive. The [App Links statement](web/public/.well-known/assetlinks.json) associates `linebreak.cc` with the production Android package and signing certificate. Android handles the HTTPS pairing route through its [manifest intent filter](android/app/src/main/AndroidManifest.xml).

A CLI pairing URL carries its single-use code and gateway origins in a `#fragment`. When the browser handles it, [the pairing script](web/public/pair/pair.js) validates and converts it locally to `linebreak://pair`. The Android app redeems the code directly against the gateway. [Static security headers](web/public/_headers) limit resources and scripts to the site, set `connect-src 'none'` and `Referrer-Policy: no-referrer`, and add `no-store` and `noindex` to pairing routes.

The [website](.github/workflows/deploy-web.yml) and [relay](.github/workflows/deploy-relay.yml) workflows run on changes to their respective directories on `main`. Each uploads a Worker version and activates it on the existing Cloudflare domain.

## Authentication and boundaries

- The gateway accepts configured Basic or Bearer credentials and paired-device credentials. Pairing redemption atomically consumes the unexpired code and returns a device token. The gateway stores credential and pairing code hashes. Use HTTPS termination or encrypted private transport for phone-to-gateway traffic beyond loopback.
- Remote gateway control requires `LINEBREAK_REMOTE_CONTROL=1` and configured Basic or Bearer operator credentials. Config responses use `Cache-Control: no-store`. Service control checks active sessions before changing the running gateway, and restart and stop target the managed user unit.
- Harness scoping and canonical workspace checks constrain the directories exposed through discovery, projects, and filesystem routes. Authenticated direct reads can also open regular files in `/tmp` owned by the gateway account, with a single hard link and a symlink-free path outside gateway configuration, data, and upload paths. The gateway checks ownership for uploads and media. ACP workers operate with the Linux account's access and the adapter's own permission model.
- The gateway validates callback origins and scopes device registration to the authenticated principal. The relay stores token routing and forwards encrypted boxes. Notification content is decrypted on the phone.
- The website supplies static assets to the browser. The gateway URL and pairing code stay in the fragment until handed to Android. For reporting and disclosure, see the [security policy](SECURITY.md).
