#!/usr/bin/env bash
# Verify that Android packaging retained every native runtime required at launch.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
APK="${1:-$ROOT/app/android/build/outputs/apk/debug/android-debug.apk}"

if [[ ! -f "$APK" ]]; then
  echo "error: Android APK not found: $APK" >&2
  exit 1
fi

CONTENTS="$(unzip -Z1 "$APK")"
for abi in arm64-v8a x86_64; do
  for library in liblumina_ffi.so libjnidispatch.so; do
    path="lib/$abi/$library"
    if ! grep -Fxq "$path" <<<"$CONTENTS"; then
      echo "error: Android APK is missing $path" >&2
      exit 1
    fi
  done
  echo "verified Android APK runtimes: $abi"
done

python3 "$ROOT/scripts/check-android-registrars.py" "$APK"
