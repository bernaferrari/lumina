#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT/rust"
. "$ROOT/scripts/native-build-env.sh"

echo "==> Building lumina-ffi (debug)..."
cargo build -p lumina-ffi

echo "==> Generating UniFFI Kotlin bindings..."
mkdir -p ../shared/engine/generated/uniffi
BINDGEN_ARGS=(--features bindgen-cli --bin uniffi-bindgen -- generate --language kotlin --library --out-dir ../shared/engine/generated/uniffi)
cargo run "${BINDGEN_ARGS[@]}" target/debug/liblumina_ffi.so 2>/dev/null \
  || cargo run "${BINDGEN_ARGS[@]}" target/debug/liblumina_ffi.dylib

echo "Done."
