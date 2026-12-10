# Working on LiNEBREAK

Start at the [README](README.md) for user setup and configuration. Use [Architecture](ARCHITECTURE.md) to find the owning module, route, or storage boundary. The [contributor guide](CONTRIBUTING.md) covers pull requests and the [security policy](SECURITY.md) covers disclosure.

## Scope and approvals

- Edit only the subprojects or root files the request authorizes. Leave unrelated work in place.
- Ask before changing a wire contract or persisted key, or deploying to live infrastructure.
- Never restart `linebreak.service` while it is serving an active agent session. Give the user the results before any authorized restart.
- Prefer the existing module, route, and data model. Check the producer and consumer together when working on shared behavior.

## Versioning

[VERSION](VERSION) is the source of truth. The [version bump script](scripts/bump-version.py) keeps it in sync with [Cargo.toml](gateway/Cargo.toml) and [Cargo.lock](gateway/Cargo.lock). [Android Gradle](android/app/build.gradle.kts) reads `VERSION` for `versionName` and uses an epoch-based `versionCode` with a local counter. `LINEBREAK_VERSION_NAME` and `LINEBREAK_VERSION_CODE` can override those values.

Choose the bump that fits the release change and run it from the root.

| Command | Use for |
| --- | --- |
| `scripts/bump-version.py patch` | Bug fixes, polish, docs and tooling changes, and internal refactors. |
| `scripts/bump-version.py minor` | User-facing features or backward-compatible protocol or CLI additions. |
| `scripts/bump-version.py major` | Breaking wire, configuration, or compatibility changes. |

Use the script for coordinated bumps. Keep manual version edits out of individual manifests. The [release workflow](.github/workflows/release.yml) expects the tag `v<VERSION>` and publishes the signed APK and Linux release archives to GitHub Releases.

## Conventions and protected behavior

- Use `LiNEBREAK*` with that casing for PascalCase Android symbols, themes, and manifest components. Use `linebreak` for lowercase keys, paths, resource names, and the CLI, and `LINEBREAK_` for project environment variables.
- CLI documentation and tests should use `linebreak help`, `linebreak help <cmd>`, and `linebreak version`. Keep service output in the parsed systemd cards and JSON.
- For a public-release check, use `linebreak update --check`. Test binary replacement on an isolated copy with `--no-restart`. The service restart approval applies to updates too. See [Updating](README.md#updating).
- Preserve the built-in ACP harnesses (`opencode`, `antigravity`, `codex`, `claude`, `deepseek`, `muse`) and OpenCode Zen/Go provider code, assets, and tests, along with composer `SpeechRecognizer` dictation and license and attribution notices.
- Keep the General settings keys `experimental-hide-models`, `experimental-sound-effects`, and `experimental-in-app-browser` (enabled by default).
- Match the default Android strings across all 56 locales for user-visible changes. Keep format arguments, plurals, and escaping compatible.
- Keep partial-detent Android bottom sheets on `rememberBottomSheetState` with explicit `enabledValues`, and keep the Material3 strict-offset workaround in [LiNEBREAKApplication.kt](android/app/src/main/kotlin/cc/linebreak/app/LiNEBREAKApplication.kt).
- Keep keystores, `google-services.json`, and credentials out of Git. Logs must omit tokens, passwords, private keys, callback URLs, and encrypted `box` payloads. Gateway auth variables stay out of ACP child processes.
- Preserve the website's CSP and no-referrer rules in [_headers](web/public/_headers) (no inline scripts or inline `style` attributes, including in SVG assets). Pairing secrets stay on the fragment-to-app path.

## Verification and done criteria

Run the checks for every touched component. These commands start from the repository root and follow [CI](.github/workflows/ci.yml). Android builds use SDK 37.1 and JDK 17. The release workflow uses Build Tools 37.0.0 to verify the APK signature.

| Area | Commands |
| --- | --- |
| Gateway | `(cd gateway && cargo +stable fmt --check && cargo +stable clippy --locked --all-targets && cargo +stable test --locked)` |
| Android | `python3 android/scripts/translations.py all` and `(cd android && ./gradlew testDebugUnitTest lintDebug assembleDebug)` |
| Relay | `(cd relay && node --test)` |
| Scripts | `sh -n web/public/install.sh` and `python3 -m py_compile scripts/bump-version.py` |

For website changes, check `node --check web/public/theme.js`, `node --check web/public/copy.js`, `node --check web/public/pair/pair.js`, and `python3 -m json.tool web/public/.well-known/assetlinks.json > /dev/null`. Run `(cd web && npx wrangler deploy --dry-run)` and verify the affected pages at mobile and desktop widths in both themes. For pairing changes, check the handoff and verify that pairing data stays local.

A change is done when the relevant checks pass and `git diff --check` is clean. Report the exact checks run and any validation that remains.
