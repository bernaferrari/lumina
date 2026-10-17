#!/usr/bin/env bash
# Compile the production Swift received-file error mapping against same-build
# UniFFI bindings generated from the current debug FFI library.
#
# Requires: macOS with Xcode (xcrun swiftc) and a host debug build of lumina-ffi:
#   cargo build -p lumina-ffi --lib --bin uniffi-bindgen --features bindgen-cli --manifest-path rust/Cargo.toml
# Runs in the CI macOS Rust job after that build; not part of scripts/test-workflows.py.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
for required in "$ROOT/rust/target/debug/uniffi-bindgen" "$ROOT/rust/target/debug/liblumina_ffi.dylib"; do
  if [[ ! -f "$required" ]]; then
    echo "error: missing $required; run: cargo build -p lumina-ffi --lib --bin uniffi-bindgen --features bindgen-cli --manifest-path rust/Cargo.toml" >&2
    exit 1
  fi
done
OUTPUT="$(mktemp -d "${TMPDIR:-/tmp}/lumina-ios-received-file-errors.XXXXXX")"
trap 'rm -rf "$OUTPUT"' EXIT
# The caller supplies the current normal debug producer; this gate generates
# exact same-build Swift error bindings, never substitutes a handwritten enum.
cd "$ROOT/rust"
"$ROOT/rust/target/debug/uniffi-bindgen" generate --language swift --library \
  --out-dir "$OUTPUT" "$ROOT/rust/target/debug/liblumina_ffi.dylib"
xcrun swiftc -swift-version 5 -parse-as-library \
  -I "$OUTPUT" -Xcc "-fmodule-map-file=$OUTPUT/lumina_ffiFFI.modulemap" \
  -L "$ROOT/rust/target/debug" -l lumina_ffi \
  -Xlinker -rpath -Xlinker "$ROOT/rust/target/debug" \
  "$OUTPUT/lumina_ffi.swift" \
  "$ROOT/shared/engine/lumina-ffi-ios/Sources/LuminaReceivedFileError.swift" \
  "$ROOT/scripts/fixtures/ios-received-file-errors.swift" \
  -o "$OUTPUT/receipt-errors-check"
"$OUTPUT/receipt-errors-check"
