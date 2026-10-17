#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT/rust"
. "$ROOT/scripts/native-build-env.sh"

echo "==> Building lumina-ffi (debug)..."
cargo build --locked -j "$LUMINA_BUILD_JOBS" -p lumina-ffi

echo "==> Generating UniFFI Kotlin bindings..."
mkdir -p ../shared/engine/generated/uniffi/desktop
BINDGEN_ARGS=(--features bindgen-cli --bin uniffi-bindgen -- generate --language kotlin --library --out-dir ../shared/engine/generated/uniffi/desktop)
case "$(uname -s)" in
  Darwin) FFI_LIBRARY=target/debug/liblumina_ffi.dylib ;;
  MINGW*|MSYS*|CYGWIN*) FFI_LIBRARY=target/debug/lumina_ffi.dll ;;
  *) FFI_LIBRARY=target/debug/liblumina_ffi.so ;;
esac
cargo run --locked -j "$LUMINA_BUILD_JOBS" "${BINDGEN_ARGS[@]}" "$FFI_LIBRARY"

echo "Done."
