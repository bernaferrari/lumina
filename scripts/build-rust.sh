#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT/rust"

TARGET="${1:-release}"
EXTRA_ARGS=()
if [[ "$TARGET" == "release" ]]; then
  EXTRA_ARGS=(--release)
fi

echo "==> Building Rust workspace ($TARGET)..."
cargo build "${EXTRA_ARGS[@]}" --workspace

echo "==> Building Android arm64 FFI..."
if command -v cargo-ndk &>/dev/null; then
  cargo ndk -t arm64-v8a -t x86_64 \
    -o ../shared/engine/src/androidMain/jniLibs \
    build "${EXTRA_ARGS[@]}" --no-default-features -p lumina-ffi
else
  echo "cargo-ndk not found — skipping Android native libs (install: cargo install cargo-ndk)"
fi

echo "==> Generating UniFFI Kotlin bindings..."
mkdir -p ../shared/engine/generated/uniffi
BINDGEN_ARGS=(--bin uniffi-bindgen -- generate --language kotlin --library --out-dir ../shared/engine/generated/uniffi)
if [[ "$TARGET" == "release" ]]; then
  cargo run "${BINDGEN_ARGS[@]}" target/release/liblumina_ffi.dylib 2>/dev/null \
    || cargo run "${BINDGEN_ARGS[@]}" target/release/liblumina_ffi.so 2>/dev/null \
    || cargo run "${BINDGEN_ARGS[@]}" target/debug/liblumina_ffi.dylib
else
  cargo run "${BINDGEN_ARGS[@]}" target/debug/liblumina_ffi.dylib 2>/dev/null \
    || cargo run "${BINDGEN_ARGS[@]}" target/debug/liblumina_ffi.so
fi

echo "Done."