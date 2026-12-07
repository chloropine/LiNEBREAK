#!/usr/bin/env python3
"""Bump LiNEBREAK's shared release version."""
import argparse
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parent.parent
NUMBER = r"(?:0|[1-9][0-9]*)"
PRERELEASE = rf"(?:{NUMBER}|[0-9]*[A-Za-z-][0-9A-Za-z-]*)"
SEMVER = re.compile(
    rf"({NUMBER})\.({NUMBER})\.({NUMBER})"
    rf"(?:-{PRERELEASE}(?:\.{PRERELEASE})*)?"
    r"(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?"
)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("version", metavar="patch | minor | major | <exact-semver>")
    args = parser.parse_args()
    version_file = ROOT / "VERSION"
    manifest = ROOT / "gateway/Cargo.toml"
    lockfile = ROOT / "gateway/Cargo.lock"
    old = version_file.read_text().strip()
    current = SEMVER.fullmatch(old)
    if current is None:
        parser.error("VERSION does not contain a valid SemVer version")

    increments = ("major", "minor", "patch")
    if args.version in increments:
        index = increments.index(args.version)
        parts = [int(value) for value in current.groups()]
        parts[index] += 1
        parts[index + 1:] = [0] * (len(parts) - index - 1)
        new = ".".join(map(str, parts))
    else:
        new = args.version
        if SEMVER.fullmatch(new) is None:
            parser.error("expected patch, minor, major or an exact SemVer version")

    manifest_text = manifest.read_text()
    package = re.search(r"(?m)^\[package\]\n(?:[^\[]*\n)?version = \"([^\"\n]+)\"$", manifest_text)
    if package is None or package[1] != old:
        parser.error("gateway/Cargo.toml package version does not match VERSION")
    start, end = package.span(1)
    originals = {path: path.read_bytes() for path in (version_file, manifest, lockfile)}
    try:
        version_file.write_text(new + "\n")
        manifest.write_text(manifest_text[:start] + new + manifest_text[end:])
        subprocess.run(["cargo", "update", "--workspace"], cwd=manifest.parent, check=True)
    except (OSError, subprocess.SubprocessError, KeyboardInterrupt) as error:
        for path, contents in originals.items():
            path.write_bytes(contents)
        parser.exit(1, f"Could not update the version. Restored the original files. {error}\n")
    print(f"{old} -> {new}")


if __name__ == "__main__":
    main()
