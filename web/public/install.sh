#!/bin/sh
set -eu

fail() {
    printf 'LiNEBREAK: %s\n' "$*" >&2
    exit 1
}

[ "$(uname -s)" = Linux ] || fail "This installer requires Linux."
bin_dir="$HOME/.local/bin"
target="$bin_dir/linebreak"

case $#:$* in
    0:) ;;
    1:--uninstall)
        if [ -x "$target" ]; then
            "$target" service uninstall || printf 'Could not remove the user service automatically.\n' >&2
        elif command -v linebreak >/dev/null 2>&1; then
            linebreak service uninstall || printf 'Could not remove the user service automatically.\n' >&2
        fi
        rm -f -- "$target"
        printf '%s\n' 'Removed the local LiNEBREAK binary. ~/.linebreak was left intact.' \
            'To delete configuration and data too, run: rm -rf ~/.linebreak'
        exit 0
        ;;
    *) fail "Usage: sh install.sh [--uninstall]" ;;
esac

case $(uname -m) in
    x86_64) arch=x86_64 ;;
    aarch64|arm64) arch=aarch64 ;;
    *) fail "Unsupported CPU architecture: $(uname -m)" ;;
esac

releases=https://github.com/chloropine/LiNEBREAK/releases
if [ -n "${LINEBREAK_VERSION:-}" ]; then
    case "$LINEBREAK_VERSION" in
        *[!0-9A-Za-z.+-]*) fail "LINEBREAK_VERSION must be a release tag such as v0.1.1." ;;
    esac
    printf '%s\n' "$LINEBREAK_VERSION" |
        LC_ALL=C grep -Eq '^v[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z-]+(\.[0-9A-Za-z-]+)*)?(\+[0-9A-Za-z-]+(\.[0-9A-Za-z-]+)*)?$' ||
        fail "LINEBREAK_VERSION must be a release tag such as v0.1.1."
    download="$releases/download/$LINEBREAK_VERSION"
else
    download="$releases/latest/download"
fi
asset="linebreak-linux-$arch.tar.gz"

umask 077
work=$(mktemp -d)
staged=
cleanup() {
    if [ -n "$staged" ]; then rm -f -- "$staged"; fi
    rm -rf -- "$work"
}
trap cleanup EXIT
trap 'exit 1' HUP INT TERM

printf 'Downloading %s\n' "$asset"
curl -fsSL --proto '=https' --proto-redir '=https' "$download/$asset" -o "$work/$asset"
curl -fsSL --proto '=https' --proto-redir '=https' "$download/$asset.sha256" -o "$work/$asset.sha256"
expected=$(awk 'NR == 1 { print tolower($1) }' "$work/$asset.sha256")
[ "${#expected}" -eq 64 ] || fail "The release checksum is invalid."
case "$expected" in *[!0-9a-f]*) fail "The release checksum is invalid." ;; esac

if command -v sha256sum >/dev/null 2>&1; then
    checksum=$(sha256sum < "$work/$asset")
elif command -v shasum >/dev/null 2>&1; then
    checksum=$(shasum -a 256 < "$work/$asset")
else
    fail "Install sha256sum or shasum first."
fi
[ "${checksum%% *}" = "$expected" ] || fail "Checksum verification failed."

mkdir -p -- "$bin_dir"
[ ! -d "$target" ] || fail "$target is a directory."
staged=$(mktemp "$bin_dir/.linebreak.XXXXXX")
tar -xOzf "$work/$asset" -- linebreak > "$staged"
[ -s "$staged" ] || fail "The release archive contains no executable."
chmod 755 "$staged"
mv -f -- "$staged" "$target"
staged=
printf 'Installed LiNEBREAK to %s\n' "$target"
case ":${PATH:-}:" in
    *":$bin_dir:"*|*":$bin_dir/:"*) ;;
    *) printf '%s\n' 'Add ~/.local/bin to PATH: export PATH="$HOME/.local/bin:$PATH"' ;;
esac
