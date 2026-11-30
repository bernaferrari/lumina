#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT/rust"

. "$ROOT/scripts/native-build-env.sh"

TARGET="${1:-release}"
case "$TARGET" in
  debug) CARGO_BUILD_ARGS=(build --locked -j "$LUMINA_BUILD_JOBS") ;;
  release) CARGO_BUILD_ARGS=(build --locked -j "$LUMINA_BUILD_JOBS" --release) ;;
  *)
    echo "error: build profile must be 'debug' or 'release'" >&2
    exit 2
    ;;
esac

MOBILE_SCOPE="${MOBILE_SCOPE:-all}"
case "$MOBILE_SCOPE" in
  all|android|ios) ;;
  *)
    echo "error: MOBILE_SCOPE must be 'all', 'android', or 'ios'" >&2
    exit 2
    ;;
esac

"$ROOT/scripts/release-metadata.sh" --root "$ROOT" --check >/dev/null

ANDROID_BASE=(-p lumina-ffi --no-default-features --features webrtc,mobile-vpx-decode,mobile-openssl,vnc-sftp,audio-encode)
IOS_FLAGS=(-p lumina-ffi --no-default-features --features webrtc,mobile-vpx-decode,mobile-openssl,vnc-sftp,audio-encode)
IOS_DIR="$ROOT/shared/engine/lumina-ffi-ios"
BINDINGS_DIR="$IOS_DIR/Sources"
VPX_VERSION="${VPX_VERSION:-1.17.0}"
OPUS_VERSION="${OPUS_VERSION:-1.6.1}"
export VPX_VERSION OPUS_VERSION
JNI_OUT="../shared/engine/src/androidMain/jniLibs"
IOS_DEPLOYMENT_TARGET="${IOS_DEPLOYMENT_TARGET:-$(sed -n 's/^lumina\.ios\.deploymentTarget=//p' "$ROOT/gradle.properties" | head -1)}"
if [[ ! "$IOS_DEPLOYMENT_TARGET" =~ ^[0-9]+\.[0-9]+$ ]]; then
  echo "error: invalid iOS deployment target: $IOS_DEPLOYMENT_TARGET" >&2
  exit 2
fi

if [[ "$MOBILE_SCOPE" != "ios" ]]; then
  # libvpx's current bindgen uses a host libclang that cannot parse NDK 30's
  # headers. Prefer the verified NDK 29 when no NDK was explicitly selected.
  android_sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
  if [[ -z "${ANDROID_NDK_HOME:-${NDK_HOME:-}}" && -f "$android_sdk/ndk/29.0.14206865/source.properties" ]]; then
    export ANDROID_NDK_HOME="$android_sdk/ndk/29.0.14206865"
  fi
  . "$ROOT/scripts/android-ndk-env.sh"
fi

export CMAKE_ARGS="${CMAKE_ARGS:--DCMAKE_POLICY_VERSION_MINIMUM=3.5}"

if [[ "$MOBILE_SCOPE" != "ios" ]]; then
  echo "==> Android JNI (arm64 + x86_64)..."
  if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    echo "error: ANDROID_NDK_HOME not found (set ANDROID_HOME or ANDROID_NDK_HOME)" >&2
    exit 1
  fi
  export ANDROID_NDK_HOME
  export NDK_HOME="$ANDROID_NDK_HOME"
fi
chmod +x "$ROOT/scripts/build-opus-mobile.sh"
"$ROOT/scripts/build-opus-mobile.sh"
chmod +x "$ROOT/scripts/build-libvpx-mobile.sh"
"$ROOT/scripts/build-libvpx-mobile.sh"

if [[ "$MOBILE_SCOPE" != "ios" ]]; then
for abi in arm64-v8a x86_64; do
  case "$abi" in
    arm64-v8a) rust_triple="aarch64-linux-android" ;;
    x86_64) rust_triple="x86_64-linux-android" ;;
  esac
  # audiopus_sys does not declare its custom OPUS_* variables as Cargo rerun
  # inputs. Remove only its cached build-script output so a prior host/dynamic
  # configuration cannot silently produce an Android library with unresolved
  # Opus symbols.
  find "target/$rust_triple/$TARGET/build" -maxdepth 1 \( -name 'audiopus_sys-*' -o -name 'env-libvpx-sys-*' \) -exec rm -rf {} + 2>/dev/null || true
  export OPUS_LIB_DIR="$ROOT/rust/vendor/opus/$OPUS_VERSION/$abi"
  export OPUS_STATIC=1
  export OPUS_NO_PKG=1
  export VPX_VERSION
  export VPX_LIB_DIR="$ROOT/rust/vendor/libvpx/$VPX_VERSION/$abi/lib"
  export VPX_INCLUDE_DIR="$ROOT/rust/vendor/libvpx/$VPX_VERSION/$abi/include"
  export VPX_STATIC=1
  export PKG_CONFIG_ALLOW_CROSS=1
  # Android 15+ can execute native code only when ELF LOAD segments are aligned
  # to 16 KB pages. Append without discarding any caller-supplied target flags.
  rustflags_var="CARGO_TARGET_$(printf %s "$rust_triple" | tr '[:lower:]-' '[:upper:]_')_RUSTFLAGS"
  page_flag="-C link-arg=-Wl,-z,max-page-size=16384"
  existing_rustflags="${!rustflags_var:-}"
  if [[ " $existing_rustflags " != *" $page_flag "* ]]; then
    export "$rustflags_var=${existing_rustflags:+$existing_rustflags }$page_flag"
  fi
  # Newer NDK clang rejects an unversioned Android target during bindgen.
  # Use the app's minimum API for both compilation and generated C bindings.
  android_api="${CARGO_NDK_PLATFORM:-$(sed -n 's/^android\.minSdk=//p' "$ROOT/gradle.properties" | head -1)}"
  if [[ ! "$android_api" =~ ^[0-9]+$ ]]; then
    echo "error: invalid Android API level: $android_api" >&2
    exit 2
  fi
  clang_args_var="BINDGEN_EXTRA_CLANG_ARGS_${rust_triple//-/_}"
  if [[ -z "${!clang_args_var:-}" ]]; then
    export "$clang_args_var=--target=${rust_triple}${android_api}"
  fi
  cargo ndk -t "$abi" -P "$android_api" -o "$JNI_OUT" "${CARGO_BUILD_ARGS[@]}" "${ANDROID_BASE[@]}"

  # Current Android NDK releases ship these tools as symlinks. Follow them
  # when locating the binary so a successful ABI build is not rejected here.
  android_readelf="$(find -L "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -path '*/bin/llvm-readelf' -type f -print -quit)"
  android_strip="$(find -L "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -path '*/bin/llvm-strip' -type f -print -quit)"
  if [[ -z "$android_readelf" ]]; then
    echo "error: llvm-readelf not found under $ANDROID_NDK_HOME" >&2
    exit 1
  fi
  if [[ "$TARGET" == "release" ]]; then
    if [[ -z "$android_strip" ]]; then
      echo "error: llvm-strip not found under $ANDROID_NDK_HOME" >&2
      exit 1
    fi
    "$android_strip" --strip-unneeded "$JNI_OUT/$abi/liblumina_ffi.so"
  fi
  android_symbols="$("$android_readelf" --dyn-syms --wide "$JNI_OUT/$abi/liblumina_ffi.so")"
  if grep -E 'UND[[:space:]]+(opus_|vpx_)' <<< "$android_symbols" >/dev/null; then
    echo "error: $abi liblumina_ffi.so contains unresolved codec symbols" >&2
    exit 1
  fi
done
fi
unset OPUS_LIB_DIR OPUS_STATIC OPUS_NO_PKG VPX_LIB_DIR VPX_INCLUDE_DIR VPX_STATIC PKG_CONFIG_ALLOW_CROSS

if [[ "$MOBILE_SCOPE" != "ios" ]]; then
  echo "==> Android Kotlin bindings from the same Android build before stripping"
  # Android bindings live in their own directory (generated/uniffi/android):
  # the Android library is built with different features than the desktop
  # dylib, so sharing one output directory let the last build win.
  # UniFFI reads the regular ELF symbol table, which release JNI stripping removes.
  # Extract metadata from the same Cargo build; validate both shipped ABIs below.
  mobile_target_dir="$(cargo metadata --locked --offline --no-deps --format-version 1 | python3 -c 'import json, sys; print(json.load(sys.stdin)["target_directory"])')"
  android_metadata_library="$mobile_target_dir/aarch64-linux-android/$TARGET/liblumina_ffi.so"
  if [[ ! -f "$android_metadata_library" ]]; then
    echo "error: missing same-build Android UniFFI metadata library: $android_metadata_library" >&2
    exit 1
  fi
  rm -rf ../shared/engine/generated/uniffi/android
  mkdir -p ../shared/engine/generated/uniffi/android
  env -u VPX_VERSION cargo run --locked -j "$LUMINA_BUILD_JOBS" --features bindgen-cli --bin uniffi-bindgen -- generate --language kotlin --library \
    --out-dir ../shared/engine/generated/uniffi/android "$android_metadata_library"
  "$ROOT/scripts/check-android-jni.sh"
fi
if [[ "$MOBILE_SCOPE" == "android" ]]; then
  echo "==> iOS targets skipped (MOBILE_SCOPE=android)"
  exit 0
fi
echo "==> iOS static libraries (arm64 device + arm64 simulator)..."
export IPHONEOS_DEPLOYMENT_TARGET="$IOS_DEPLOYMENT_TARGET"
for arch in aarch64-apple-ios-sim aarch64-apple-ios; do
  # Stale audiopus/env-libvpx build scripts may link Homebrew/macOS objects.
  find "target/$arch/${TARGET}/build" -maxdepth 1 \( -name 'audiopus_sys-*' -o -name 'env-libvpx-sys-*' \) -exec rm -rf {} + 2>/dev/null || true
  export VPX_VERSION
  export VPX_STATIC=1
  export VPX_LIB_DIR="$ROOT/rust/vendor/libvpx/$VPX_VERSION/$arch/lib"
  export VPX_INCLUDE_DIR="$ROOT/rust/vendor/libvpx/$VPX_VERSION/$arch/include"
  export PKG_CONFIG_ALLOW_CROSS=1
  export OPUS_LIB_DIR="$ROOT/rust/vendor/opus/$OPUS_VERSION/$arch"
  export OPUS_STATIC=1
  export OPUS_NO_PKG=1
  if [[ "$arch" == *sim* ]]; then
    sim_sdk="$(xcrun --sdk iphonesimulator --show-sdk-path)"
    export BINDGEN_EXTRA_CLANG_ARGS="-isysroot $sim_sdk -target arm64-apple-ios${IOS_DEPLOYMENT_TARGET}-simulator"
  else
    ios_sdk="$(xcrun --sdk iphoneos --show-sdk-path)"
    export BINDGEN_EXTRA_CLANG_ARGS="-isysroot $ios_sdk -target arm64-apple-ios${IOS_DEPLOYMENT_TARGET}"
  fi
  cargo "${CARGO_BUILD_ARGS[@]}" "${IOS_FLAGS[@]}" --target "$arch"
  unset BINDGEN_EXTRA_CLANG_ARGS
done
unset OPUS_LIB_DIR OPUS_STATIC OPUS_NO_PKG VPX_LIB_DIR VPX_INCLUDE_DIR VPX_STATIC VPX_VERSION PKG_CONFIG_ALLOW_CROSS IPHONEOS_DEPLOYMENT_TARGET BINDGEN_EXTRA_CLANG_ARGS

mkdir -p "$BINDINGS_DIR"

echo "==> Desktop dylib for Kotlin UniFFI bindings..."
# Always let Cargo check source freshness before binding generation. Testing
# only for file existence can regenerate Kotlin from a stale desktop dylib
# after a Rust FFI surface changes.
cargo "${CARGO_BUILD_ARGS[@]}" -p lumina-ffi

echo "==> UniFFI bindings (desktop Kotlin + iOS Swift)..."
mkdir -p ../shared/engine/generated/uniffi/desktop
rm -f "$BINDINGS_DIR/lumina_ffi.swift" "$BINDINGS_DIR/lumina_ffiFFI.h" "$BINDINGS_DIR/lumina_ffiFFI.modulemap"
cargo run --locked -j "$LUMINA_BUILD_JOBS" --features bindgen-cli --bin uniffi-bindgen -- generate --language kotlin --library \
  --out-dir ../shared/engine/generated/uniffi/desktop \
  "target/${TARGET}/liblumina_ffi.dylib"

cargo run --locked -j "$LUMINA_BUILD_JOBS" --features bindgen-cli --bin uniffi-bindgen -- generate --language swift --library \
  --out-dir "$BINDINGS_DIR" \
  "target/aarch64-apple-ios-sim/${TARGET}/liblumina_ffi.a"

# UniFFI's generated Swift/C output can contain whitespace-only lines and
# trailing spaces. Normalize those generated inputs before copying them into
# both XCFramework slices so local diff checks and artifact identity checks are
# deterministic across bindgen versions.
for generated in "$BINDINGS_DIR/lumina_ffi.swift" "$BINDINGS_DIR/lumina_ffiFFI.h" "$BINDINGS_DIR/lumina_ffiFFI.modulemap"; do
  if [[ -f "$generated" ]]; then
    perl -pi -e 's/[ \t]+$//' "$generated"
  fi
done

echo "==> iOS XCFramework (arm64 only)..."
rm -rf "$IOS_DIR/LuminaRustFFI.xcframework"
xcodebuild -create-xcframework \
  -library "target/aarch64-apple-ios/${TARGET}/liblumina_ffi.a" \
  -headers "$BINDINGS_DIR" \
  -library "target/aarch64-apple-ios-sim/${TARGET}/liblumina_ffi.a" \
  -headers "$BINDINGS_DIR" \
  -output "$IOS_DIR/LuminaRustFFI.xcframework"

"$ROOT/scripts/check-ios-artifact.sh" --root "$ROOT"

echo "==> Pruning mobile cross-target artifacts (outputs are in jniLibs/ + xcframework)..."
"$ROOT/scripts/prune-rust-target.sh" mobile

echo "Done. Local iOS source/binding/XCFramework consistency check passed; signing and device validation remain outside this script."
