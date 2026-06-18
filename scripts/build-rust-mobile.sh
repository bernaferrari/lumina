#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT/rust"

TARGET="${1:-release}"
EXTRA=()
[[ "$TARGET" == "release" ]] && EXTRA+=(--release)

ANDROID_FLAGS=(-p lumina-ffi --no-default-features --features webrtc)
IOS_FLAGS=(-p lumina-ffi --no-default-features --features webrtc,mobile-vpx-decode)
IOS_DIR="$ROOT/shared/engine/lumina-ffi-ios"
BINDINGS_DIR="$IOS_DIR/Sources"

echo "==> Android JNI (arm64 + x86_64)..."
cargo ndk -t arm64-v8a -t x86_64 \
  -o ../shared/engine/src/androidMain/jniLibs \
  build "${EXTRA[@]}" "${ANDROID_FLAGS[@]}"

echo "==> iOS static libraries (arm64 device + arm64 simulator)..."
for arch in aarch64-apple-ios-sim aarch64-apple-ios; do
  cargo build "${EXTRA[@]}" "${IOS_FLAGS[@]}" --target "$arch"
done

mkdir -p "$BINDINGS_DIR"

echo "==> Desktop dylib for Kotlin UniFFI bindings..."
if [[ ! -f "target/${TARGET}/liblumina_ffi.dylib" ]]; then
  cargo build "${EXTRA[@]}" -p lumina-ffi
fi

echo "==> UniFFI bindings..."
mkdir -p ../shared/engine/generated/uniffi
cargo run --bin uniffi-bindgen -- generate --language kotlin --library \
  --out-dir ../shared/engine/generated/uniffi \
  "target/${TARGET}/liblumina_ffi.dylib"

cargo run --bin uniffi-bindgen -- generate --language swift --library \
  --out-dir "$BINDINGS_DIR" \
  "target/aarch64-apple-ios-sim/${TARGET}/liblumina_ffi.a"

echo "==> iOS XCFramework (arm64 only)..."
rm -rf "$IOS_DIR/LuminaRustFFI.xcframework"
xcodebuild -create-xcframework \
  -library "target/aarch64-apple-ios/${TARGET}/liblumina_ffi.a" \
  -headers "$BINDINGS_DIR" \
  -library "target/aarch64-apple-ios-sim/${TARGET}/liblumina_ffi.a" \
  -headers "$BINDINGS_DIR" \
  -output "$IOS_DIR/LuminaRustFFI.xcframework"

echo "==> Pruning mobile cross-target artifacts (outputs are in jniLibs/ + xcframework)..."
"$ROOT/scripts/prune-rust-target.sh" mobile

echo "Done."