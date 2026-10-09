#!/usr/bin/env bash
# Compiled products belong in local builds or release artifacts.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
patterns=(
  '*.apk' '*.aab' '*.ipa' '*.a' '*.so' '*.so.*' '*.dylib' '*.dll' '*.exe' \
  '*.jar' '*.dmg' '*.deb' '*.rpm' '*.msi' '*.zip' \
  'dist/**' 'rust/target/**' 'shared/engine/src/androidMain/jniLibs/**' \
  'shared/engine/lumina-ffi-ios/LuminaRustFFI.xcframework/**' \
  ':!gradle/wrapper/gradle-wrapper.jar'
)
tracked="$(git -C "$ROOT" ls-files -- "${patterns[@]}")"
if [[ -n "$tracked" ]]; then
  printf 'error: compiled artifacts are tracked in Git:\n%s\n' "$tracked" >&2
  exit 1
fi
case "${1:-}" in
  "") ;;
  --history)
    if [[ "$(git -C "$ROOT" rev-parse --is-shallow-repository)" == true ]]; then
      echo "error: full history is required; fetch with --unshallow first" >&2
      exit 1
    fi
    historical="$(git -C "$ROOT" rev-list --objects HEAD -- "${patterns[@]}")"
    if [[ -n "$historical" ]]; then
      printf 'error: compiled artifacts remain in branch history:\n%s\n' "$historical" >&2
      exit 1
    fi
    ;;
  *) echo "usage: $0 [--history]" >&2; exit 2 ;;
esac
echo "verified: no compiled artifacts tracked (Gradle wrapper allowed)"
