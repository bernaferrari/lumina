#!/usr/bin/env bash
# Compile the production Swift host encoder against same-build UniFFI bindings and
# round-trip a real VideoToolbox H.264 keyframe through the owned native decoder.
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
OUTPUT="$(mktemp -d "${TMPDIR:-/tmp}/lumina-ios-host-encoder.XXXXXX")"
trap 'rm -rf "$OUTPUT"' EXIT
ENCODER="${LUMINA_HOST_ENCODER_SOURCE:-$ROOT/shared/engine/lumina-ffi-ios/Sources/LuminaHostVideoEncoder.swift}"
# Exercise the real Swift encoder against the same owned native H264 decoder
# used by the app. The caller builds the native library before this gate.
cd "$ROOT/rust"
"$ROOT/rust/target/debug/uniffi-bindgen" generate --language swift --library \
  --out-dir "$OUTPUT" "$ROOT/rust/target/debug/liblumina_ffi.dylib"
xcrun swiftc -swift-version 5 -parse-as-library -D LUMINA_HOST_ENCODER_TESTS \
  -I "$OUTPUT" -Xcc "-fmodule-map-file=$OUTPUT/lumina_ffiFFI.modulemap" \
  -L "$ROOT/rust/target/debug" -l lumina_ffi \
  -Xlinker -rpath -Xlinker "$ROOT/rust/target/debug" \
  "$OUTPUT/lumina_ffi.swift" "$ENCODER" "$ROOT/shared/engine/lumina-ffi-ios/Sources/LuminaH264WirePacket.swift" \
  "$ROOT/shared/engine/lumina-ffi-ios/Sources/LuminaHostCaptureOwner.swift" \
  "$ROOT/scripts/fixtures/ios-host-encoder.swift" \
  -o "$OUTPUT/encoder-check"
"$OUTPUT/encoder-check"
