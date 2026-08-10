#!/usr/bin/env bash
# Reject Android JNI artifacts that would crash at dlopen because codec symbols
# were accidentally left for the Android runtime to resolve.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JNI_ROOT="$ROOT/shared/engine/src/androidMain/jniLibs"

find_readelf() {
  if command -v llvm-readelf >/dev/null 2>&1; then
    command -v llvm-readelf
    return
  fi
  if command -v readelf >/dev/null 2>&1; then
    command -v readelf
    return
  fi

  local android_home="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
  local ndk="${ANDROID_NDK_HOME:-${NDK_HOME:-}}"
  if [[ -n "$ndk" ]]; then
    find "$ndk/toolchains/llvm/prebuilt" -path '*/bin/llvm-readelf' -type f -print -quit
  elif [[ -d "$android_home/ndk" ]]; then
    find -L "$android_home/ndk" -path '*/toolchains/llvm/prebuilt/*/bin/llvm-readelf' -type f -print | sort -V | tail -1
  fi
}

READELF="$(find_readelf)"
if [[ -z "$READELF" ]]; then
  echo "error: llvm-readelf/readelf is required to verify Android JNI libraries" >&2
  exit 1
fi

for abi in arm64-v8a x86_64; do
  library="$JNI_ROOT/$abi/liblumina_ffi.so"
  if [[ ! -f "$library" ]]; then
    echo "error: missing Android JNI library: $library" >&2
    exit 1
  fi
  if LC_ALL=C "$READELF" --dyn-syms "$library" | grep -Eq 'UND[[:space:]]+(opus_|vpx_)'; then
    echo "error: $library contains unresolved Opus/libvpx symbols" >&2
    LC_ALL=C "$READELF" --dyn-syms "$library" | grep -E 'UND[[:space:]]+(opus_|vpx_)' >&2
    exit 1
  fi
  echo "verified Android JNI symbols: $abi"
done
