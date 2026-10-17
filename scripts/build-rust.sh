#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT/rust"

. "$ROOT/scripts/native-build-env.sh"

TARGET="${1:-release}"
CARGO_BUILD_ARGS=(build --locked -j "$LUMINA_BUILD_JOBS")
if [[ "$TARGET" == "release" ]]; then
  CARGO_BUILD_ARGS+=(--release)
fi

HOST_FEATURES=(-p lumina-host-agent)
if [[ "$(uname -s)" == "Darwin" ]]; then
  HOST_FEATURES=(--features macos-hw -p lumina-host-agent)
  echo "==> macOS: enabling ScreenCaptureKit (video + system audio) + VideoToolbox for host agent"
elif [[ "$(uname -s)" =~ ^(MINGW|MSYS|CYGWIN) ]] || [[ "${OS:-}" == "Windows_NT" ]]; then
  HOST_FEATURES=(--features windows-hw -p lumina-host-agent)
  echo "==> Windows: enabling Media Foundation H264 hardware encoder for host agent"
elif [[ "$(uname -s)" == "Linux" ]]; then
  if pkg-config --exists libva libva-drm 2>/dev/null; then
    HOST_FEATURES=(--features linux-software-h264,linux-vaapi -p lumina-host-agent)
    echo "==> Linux: enabling VA-API hardware H264, with CPU H264 as the fallback"
  else
    HOST_FEATURES=(--features linux-software-h264 -p lumina-host-agent)
    echo "==> Linux: enabling CPU H264 for the native host (install libva for hardware encoding)"
  fi
fi

echo "==> Building Rust workspace ($TARGET)..."
cargo "${CARGO_BUILD_ARGS[@]}" --workspace
if ((${#HOST_FEATURES[@]} > 0)); then
  cargo "${CARGO_BUILD_ARGS[@]}" "${HOST_FEATURES[@]}"
fi

echo "==> Building Android arm64 FFI..."
if [[ "${SKIP_MOBILE:-0}" == "1" ]]; then
  echo "SKIP_MOBILE=1 — skipping Android native libraries"
else
  MOBILE_SCOPE=android "$ROOT/scripts/build-rust-mobile.sh" "$TARGET"
fi

if [[ "$TARGET" == "release" ]]; then
  echo "==> Generating UniFFI Kotlin bindings (release)..."
  mkdir -p ../shared/engine/generated/uniffi/desktop
  BINDGEN_ARGS=(--features bindgen-cli --bin uniffi-bindgen -- generate --language kotlin --library --out-dir ../shared/engine/generated/uniffi/desktop)
  FFI_LIBRARY=""
  for candidate in \
    target/release/liblumina_ffi.dylib \
    target/release/liblumina_ffi.so \
    target/release/lumina_ffi.dll; do
    if [[ -f "$candidate" ]]; then
      FFI_LIBRARY="$candidate"
      break
    fi
  done
  if [[ -z "$FFI_LIBRARY" ]]; then
    echo "FAIL: release liblumina_ffi library was not produced" >&2
    exit 1
  fi
  cargo run --locked -j "$LUMINA_BUILD_JOBS" "${BINDGEN_ARGS[@]}" "$FFI_LIBRARY"
else
  "$ROOT/scripts/bindgen-kotlin.sh"
fi

echo "Done."
