#!/usr/bin/env bash
# Generated mobile binaries belong in local builds or release artifacts.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
tracked="$(git -C "$ROOT" ls-files -- '*.apk' '*.aab' '*.ipa' 'shared/engine/src/androidMain/jniLibs/**')"
if [[ -n "$tracked" ]]; then
  printf 'error: generated mobile artifacts are tracked in Git:\n%s\n' "$tracked" >&2
  exit 1
fi
echo "verified: no generated mobile binaries tracked"
