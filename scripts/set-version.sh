#!/usr/bin/env bash
# Usage: scripts/set-version.sh 1.2.3
# Sets the same version in the PC app (Cargo.toml, tauri.conf.json) and the Android app
# (versionName and a versionCode derived from it: 1.2.3 -> 10203).
set -euo pipefail
v="${1:-}"
[[ "$v" =~ ^([0-9]+)\.([0-9]+)\.([0-9]+)$ ]] || { echo "Usage: $0 MAJOR.MINOR.PATCH" >&2; exit 1; }
code=$(( BASH_REMATCH[1] * 10000 + BASH_REMATCH[2] * 100 + BASH_REMATCH[3] ))
root="$(cd "$(dirname "$0")/.." && pwd)"

# First `version = "..."` line is the [package] version.
sed -i -E '0,/^version = "[^"]*"/s//version = "'"$v"'"/' "$root/pc/src-tauri/Cargo.toml"
sed -i -E 's/("version": ")[^"]*(")/\1'"$v"'\2/' "$root/pc/src-tauri/tauri.conf.json"
sed -i -E 's/(versionName = ")[^"]*(")/\1'"$v"'\2/; s/(versionCode = )[0-9]+/\1'"$code"'/' "$root/android/app/build.gradle.kts"
echo "Version set to $v (Android versionCode $code)"
