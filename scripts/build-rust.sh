#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT/rust"

TARGET="${1:-release}"
EXTRA_ARGS=()
if [[ "$TARGET" == "release" ]]; then
  EXTRA_ARGS=(--release)
fi

HOST_FEATURES=()
if [[ "$(uname -s)" == "Darwin" ]]; then
  HOST_FEATURES=(--features macos-hw -p lumina-host-agent)
  echo "==> macOS: enabling ScreenCaptureKit (video + system audio) + VideoToolbox for host agent"
elif [[ "$(uname -s)" =~ ^(MINGW|MSYS|CYGWIN) ]] || [[ "${OS:-}" == "Windows_NT" ]]; then
  HOST_FEATURES=(--features windows-hw -p lumina-host-agent)
  echo "==> Windows: enabling Media Foundation H264 hardware encoder for host agent"
fi

echo "==> Building Rust workspace ($TARGET)..."
cargo build "${EXTRA_ARGS[@]}" --workspace
if ((${#HOST_FEATURES[@]} > 0)); then
  cargo build "${EXTRA_ARGS[@]}" "${HOST_FEATURES[@]}"
fi

echo "==> Building Android arm64 FFI..."
if command -v cargo-ndk &>/dev/null; then
  cargo ndk -t arm64-v8a -t x86_64 \
    -o ../shared/engine/src/androidMain/jniLibs \
    build "${EXTRA_ARGS[@]}" --no-default-features -p lumina-ffi
else
  echo "cargo-ndk not found — skipping Android native libs (install: cargo install cargo-ndk)"
fi

if [[ "$TARGET" == "release" ]]; then
  echo "==> Generating UniFFI Kotlin bindings (release)..."
  mkdir -p ../shared/engine/generated/uniffi
  BINDGEN_ARGS=(--features bindgen-cli --bin uniffi-bindgen -- generate --language kotlin --library --out-dir ../shared/engine/generated/uniffi)
  cargo run "${BINDGEN_ARGS[@]}" target/release/liblumina_ffi.dylib 2>/dev/null \
    || cargo run "${BINDGEN_ARGS[@]}" target/release/liblumina_ffi.so 2>/dev/null \
    || cargo run "${BINDGEN_ARGS[@]}" target/debug/liblumina_ffi.dylib
else
  "$ROOT/scripts/bindgen-kotlin.sh"
fi

echo "Done."
