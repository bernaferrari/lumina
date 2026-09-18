#!/usr/bin/env bash
# Prebuild static libopus for mobile targets (audiopus_sys CMake cross-compile is unreliable).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OPUS_VERSION="${OPUS_VERSION:-1.5.2}"
SRC_DIR="$ROOT/rust/vendor/opus-${OPUS_VERSION}"
INSTALL_ROOT="$ROOT/rust/vendor/opus"
ARCHIVE="$ROOT/rust/vendor/opus-${OPUS_VERSION}.tar.gz"
URL="https://github.com/xiph/opus/archive/refs/tags/v${OPUS_VERSION}.tar.gz"
MOBILE_SCOPE="${MOBILE_SCOPE:-all}"

mkdir -p "$ROOT/rust/vendor"
if [[ ! -d "$SRC_DIR" ]]; then
  echo "==> Downloading opus ${OPUS_VERSION}..."
  curl -fsSL "$URL" -o "$ARCHIVE"
  tar -xzf "$ARCHIVE" -C "$ROOT/rust/vendor"
fi

build_for_android_abi() {
  local abi="$1"
  local prefix="$INSTALL_ROOT/$abi"
  if [[ -f "$prefix/lib/libopus.a" ]]; then
    echo "==> opus already built for Android $abi"
    return 0
  fi

  if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    if [[ -n "${NDK_HOME:-}" ]]; then
      ANDROID_NDK_HOME="$NDK_HOME"
    else
      local android_home="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
      if [[ -d "$android_home/ndk" ]]; then
        ANDROID_NDK_HOME="$(ls -d "$android_home/ndk/"* 2>/dev/null | sort -V | tail -1)"
        ANDROID_NDK_HOME="${ANDROID_NDK_HOME//$'\r'/}"
        ANDROID_NDK_HOME="${ANDROID_NDK_HOME//$'\n'/}"
      fi
    fi
  fi
  if [[ -z "${ANDROID_NDK_HOME:-}" ]]; then
    echo "error: ANDROID_NDK_HOME not found" >&2
    return 1
  fi

  echo "==> Building opus ${OPUS_VERSION} for Android $abi..."
  local build_dir="$ROOT/rust/target/opus-build/$abi"
  rm -rf "$build_dir"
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
  cmake --build "$build_dir" --target install -j"$(sysctl -n hw.ncpu 2>/dev/null || echo 4)"
}

build_for_ios() {
  local rust_target="$1"
  local prefix="$INSTALL_ROOT/$rust_target"
  if [[ -f "$prefix/lib/libopus.a" ]]; then
    echo "==> opus already built for $rust_target"
    return 0
  fi

  local sdk
  case "$rust_target" in
    aarch64-apple-ios) sdk=iphoneos ;;
    aarch64-apple-ios-sim) sdk=iphonesimulator ;;
    *)
      echo "unsupported iOS opus target: $rust_target" >&2
      return 1
      ;;
  esac

  echo "==> Building opus ${OPUS_VERSION} for $rust_target..."
  local build_dir="$ROOT/rust/target/opus-build/$rust_target"
  local sdkroot
  sdkroot="$(xcrun --sdk "$sdk" --show-sdk-path)"
  rm -rf "$build_dir"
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
  cmake --build "$build_dir" --target install -j"$(sysctl -n hw.ncpu 2>/dev/null || echo 4)"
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
