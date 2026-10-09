#!/usr/bin/env bash
# Compiled products belong in local builds or release artifacts.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
tracked="$(git -C "$ROOT" ls-files -- \
  '*.apk' '*.aab' '*.ipa' '*.a' '*.so' '*.so.*' '*.dylib' '*.dll' '*.exe' \
  '*.jar' '*.dmg' '*.deb' '*.rpm' '*.msi' '*.zip' \
  'dist/**' 'rust/target/**' 'shared/engine/src/androidMain/jniLibs/**' \
  'shared/engine/lumina-ffi-ios/LuminaRustFFI.xcframework/**' \
  ':!gradle/wrapper/gradle-wrapper.jar')"
if [[ -n "$tracked" ]]; then
  printf 'error: compiled artifacts are tracked in Git:\n%s\n' "$tracked" >&2
  exit 1
fi
echo "verified: no compiled artifacts tracked (Gradle wrapper allowed)"
