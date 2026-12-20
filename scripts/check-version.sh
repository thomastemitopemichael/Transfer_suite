#!/usr/bin/env bash
# Usage: scripts/check-version.sh v1.2.3
# Fails unless the tag matches the version in the PC and Android projects.
set -euo pipefail
tag="${1:-}"
v="${tag#v}"
[[ "$v" =~ ^([0-9]+)\.([0-9]+)\.([0-9]+)$ ]] || { echo "Tag '$tag' is not like v1.2.3" >&2; exit 1; }
code=$(( BASH_REMATCH[1] * 10000 + BASH_REMATCH[2] * 100 + BASH_REMATCH[3] ))
root="$(cd "$(dirname "$0")/.." && pwd)"

cargo=$(grep -m1 -E '^version = ' "$root/pc/src-tauri/Cargo.toml" | sed -E 's/.*"([^"]*)".*/\1/')
tauri=$(grep -m1 -E '"version"' "$root/pc/src-tauri/tauri.conf.json" | sed -E 's/.*: *"([^"]*)".*/\1/')
name=$(grep -m1 'versionName' "$root/android/app/build.gradle.kts" | sed -E 's/.*"([^"]*)".*/\1/')
vcode=$(grep -m1 'versionCode' "$root/android/app/build.gradle.kts" | sed -E 's/[^0-9]*([0-9]+).*/\1/')

fail=0
check() { if [ "$2" != "$3" ]; then echo "MISMATCH: $1 is '$2', expected '$3'" >&2; fail=1; fi; }
check "pc/src-tauri/Cargo.toml version" "$cargo" "$v"
check "pc/src-tauri/tauri.conf.json version" "$tauri" "$v"
check "android versionName" "$name" "$v"
check "android versionCode" "$vcode" "$code"
[ "$fail" = 0 ] && echo "Versions match $tag" || { echo "Run: scripts/set-version.sh $v" >&2; exit 1; }
