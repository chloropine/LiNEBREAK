# Contributing to LiNEBREAK

Keep each pull request focused on one change. Describe the affected component, how to reproduce the issue, and which checks you ran. Send security reports through the [private reporting process](SECURITY.md).

Run the checks for each component you change from its directory.

| Component | Checks |
| --- | --- |
| [Gateway](gateway/) | `cargo fmt --check` · `cargo clippy --locked --all-targets` · `cargo test --locked` |
| [Android](android/) | `./gradlew testDebugUnitTest lintDebug assembleDebug` |
| [Relay](relay/) | `node --test` |
| [Website](web/) | `node --check public/theme.js` · `node --check public/copy.js` · `node --check public/pair/pair.js` · `sh -n public/install.sh` · `python3 -m json.tool public/.well-known/assetlinks.json > /dev/null` · `npx wrangler deploy --dry-run` |

For Android string changes, keep the translated string keys and format arguments in sync across all 56 locales. From `android/`, run `python3 scripts/translations.py all`.

AI coding agents should follow the repository instructions in [AGENTS.md](AGENTS.md).
