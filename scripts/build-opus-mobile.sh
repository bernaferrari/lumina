#!/usr/bin/env bash
# Prebuild static libopus for mobile targets (audiopus_sys CMake cross-compile is unreliable).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
. "$ROOT/scripts/native-build-jobs.sh"
. "$ROOT/scripts/mobile-codec-cache.sh"
OPUS_VERSION="${OPUS_VERSION:-1.6.1}"
if [[ "$OPUS_VERSION" == 1.6.1 ]]; then
  OPUS_ARCHIVE_SHA256=6ffcb593207be92584df15b32466ed64bbec99109f007c82205f0194572411a1
fi
INSTALL_ROOT="$ROOT/rust/vendor/opus/$OPUS_VERSION"
URL="https://downloads.xiph.org/releases/opus/opus-${OPUS_VERSION}.tar.gz"
MOBILE_SCOPE="${MOBILE_SCOPE:-all}"

prepare_mobile_codec_source opus "$OPUS_VERSION" "${OPUS_ARCHIVE_SHA256:-}" "$URL"

build_for_android_abi() {
  local abi="$1"
  local prefix="$INSTALL_ROOT/$abi"

  . "$ROOT/scripts/android-ndk-env.sh"
  local toolchain build_key
  toolchain="$(cat "$ANDROID_NDK_HOME/source.properties")
$(mobile_codec_sha256 "$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake")
$(cmake --version)"
  build_key="$(mobile_codec_build_key "$ROOT/scripts/build-opus-mobile.sh" "$OPUS_ARCHIVE_SHA256" "" "$abi" "$toolchain")"
  if [[ -f "$prefix/lib/libopus.a" ]] &&
    grep -Fxq "$build_key" "$prefix/.lumina-build-key" 2>/dev/null; then
    echo "==> opus already built for Android $abi"
    return 0
  fi

  echo "==> Building opus ${OPUS_VERSION} for Android $abi..."
  local build_dir="$CODEC_WORK_DIR/build/$abi"
  cmake -S "$SRC_DIR" -B "$build_dir" \
    -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$abi" \
    -DANDROID_PLATFORM=android-21 \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_POLICY_VERSION_MINIMUM=3.5 \
    -DBUILD_SHARED_LIBS=OFF \
    -DOPUS_BUILD_SHARED_LIBRARY=OFF \
    -DOPUS_BUILD_TESTING=OFF \
    -DOPUS_BUILD_PROGRAMS=OFF \
    -DCMAKE_INSTALL_PREFIX="$prefix"
  cmake --build "$build_dir" --target install -j"$LUMINA_BUILD_JOBS"
  record_mobile_codec_build "$prefix" "$build_key"
}

build_for_ios() {
  local rust_target="$1"
  local prefix="$INSTALL_ROOT/$rust_target"
  local sdk
  case "$rust_target" in
    aarch64-apple-ios) sdk=iphoneos ;;
    aarch64-apple-ios-sim) sdk=iphonesimulator ;;
    *)
      echo "unsupported iOS opus target: $rust_target" >&2
      return 1
      ;;
  esac

  local sdkroot toolchain build_key
  sdkroot="$(xcrun --sdk "$sdk" --show-sdk-path)"
  toolchain="$sdkroot
$(xcrun --sdk "$sdk" --show-sdk-build-version)
$(xcrun --sdk "$sdk" clang --version)
$(cmake --version)"
  build_key="$(mobile_codec_build_key "$ROOT/scripts/build-opus-mobile.sh" "$OPUS_ARCHIVE_SHA256" "" "$rust_target" "$toolchain")"
  if [[ -f "$prefix/lib/libopus.a" ]] && grep -Fxq "$build_key" "$prefix/.lumina-build-key" 2>/dev/null; then
    echo "==> opus already built for $rust_target"
    return 0
  fi
  echo "==> Building opus ${OPUS_VERSION} for $rust_target..."
  local build_dir="$CODEC_WORK_DIR/build/$rust_target"
  cmake -S "$SRC_DIR" -B "$build_dir" \
    -DCMAKE_SYSTEM_NAME=iOS \
    -DCMAKE_OSX_SYSROOT="$sdkroot" \
    -DCMAKE_OSX_ARCHITECTURES=arm64 \
    -DCMAKE_OSX_DEPLOYMENT_TARGET=14.0 \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_POLICY_VERSION_MINIMUM=3.5 \
    -DBUILD_SHARED_LIBS=OFF \
    -DOPUS_BUILD_SHARED_LIBRARY=OFF \
    -DOPUS_BUILD_TESTING=OFF \
    -DOPUS_BUILD_PROGRAMS=OFF \
    -DCMAKE_INSTALL_PREFIX="$prefix"
  cmake --build "$build_dir" --target install -j"$LUMINA_BUILD_JOBS"
  record_mobile_codec_build "$prefix" "$build_key"
}

if [[ "$MOBILE_SCOPE" != "ios" ]]; then
  build_for_android_abi arm64-v8a
  build_for_android_abi x86_64
fi
# iOS targets need Apple's SDK tooling; skip them when xcrun is absent
# (e.g. the Linux CI Android job) instead of failing under set -e.
if [[ "$MOBILE_SCOPE" != "android" ]] && command -v xcrun >/dev/null 2>&1; then
  build_for_ios aarch64-apple-ios
  build_for_ios aarch64-apple-ios-sim
else
  echo "==> xcrun not found; skipping iOS opus targets"
fi
echo "==> opus mobile artifacts ready under $INSTALL_ROOT"
