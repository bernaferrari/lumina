#!/usr/bin/env bash
# Build static libvpx for Android and iOS (used by env-libvpx-sys cross-compile).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
. "$ROOT/scripts/native-build-jobs.sh"
. "$ROOT/scripts/mobile-codec-cache.sh"
VPX_VERSION="${VPX_VERSION:-1.17.0}"
if [[ "$VPX_VERSION" == 1.17.0 ]]; then
  VPX_ARCHIVE_SHA256=1020f184046187baa2985dbde38e0691f49c44088bca7a1842b0236c6081dc0a
fi
INSTALL_ROOT="$ROOT/rust/vendor/libvpx/$VPX_VERSION"
URL="https://github.com/webmproject/libvpx/archive/refs/tags/v${VPX_VERSION}.tar.gz"
MOBILE_SCOPE="${MOBILE_SCOPE:-all}"

PATCH_FILE="$ROOT/scripts/patches/libvpx-arm64-iphonesimulator.patch"
PATCH_SHA="$(mobile_codec_sha256 "$PATCH_FILE")"
prepare_mobile_codec_source libvpx "$VPX_VERSION" "${VPX_ARCHIVE_SHA256:-}" "$URL"
patch -p1 -d "$SRC_DIR" < "$PATCH_FILE"

build_for_android_abi() {
  local abi="$1"
  local vpx_target
  case "$abi" in
    arm64-v8a) vpx_target=arm64-android-gcc ;;
    x86_64) vpx_target=x86_64-android-gcc ;;
    *)
      echo "unsupported Android libvpx ABI: $abi" >&2
      return 1
      ;;
  esac

  . "$ROOT/scripts/android-ndk-env.sh"
  local ndk="$ANDROID_NDK_HOME"

  local prefix="$INSTALL_ROOT/$abi"
  local llvm_root
  llvm_root="$(find "$ndk/toolchains/llvm/prebuilt" -mindepth 1 -maxdepth 1 -type d -print -quit)"
  local tool_bin="$llvm_root/bin"
  local clang_prefix
  local assembler
  case "$abi" in
    arm64-v8a)
      clang_prefix=aarch64-linux-android
      assembler="$tool_bin/aarch64-linux-android21-clang"
      ;;
    x86_64)
      clang_prefix=x86_64-linux-android
      assembler="$(command -v nasm || true)"
      ;;
  esac
  if [[ "$abi" == "x86_64" && -z "$assembler" ]]; then
    echo "error: nasm is required to build Android x86_64 libvpx" >&2
    return 1
  fi
  local toolchain build_key
  toolchain="$(cat "$ndk/source.properties")
$("$tool_bin/${clang_prefix}21-clang" --version)
$("$assembler" --version)"
  build_key="$(mobile_codec_build_key "$ROOT/scripts/build-libvpx-mobile.sh" "$VPX_ARCHIVE_SHA256" "$PATCH_SHA" "$abi" "$toolchain")"
  if [[ -f "$prefix/lib/libvpx.a" ]] && grep -Fxq "$build_key" "$prefix/.lumina-build-key" 2>/dev/null; then
    echo "==> libvpx already built for Android $abi"
    return 0
  fi
  echo "==> Building libvpx ${VPX_VERSION} for Android $abi ($vpx_target)..."
  local build_dir="$CODEC_WORK_DIR/build/$abi"
  mkdir -p "$build_dir/tool-shims"
  ln -sf "$tool_bin/llvm-readelf" "$build_dir/tool-shims/readelf"
  pushd "$build_dir" >/dev/null
  PATH="$build_dir/tool-shims:$PATH" \
  CC="$tool_bin/${clang_prefix}21-clang" \
  CXX="$tool_bin/${clang_prefix}21-clang++" \
  LD="$tool_bin/${clang_prefix}21-clang++" \
  AR="$tool_bin/llvm-ar" \
  AS="$assembler" \
  NM="$tool_bin/llvm-nm" \
  RANLIB="$tool_bin/llvm-ranlib" \
  STRIP="$tool_bin/llvm-strip" \
  "$SRC_DIR/configure" \
    --target="$vpx_target" \
    --prefix="$prefix" \
    --disable-examples \
    --disable-unit-tests \
    --disable-tools \
    --disable-docs \
    --disable-install-bins \
    --enable-vp8 \
    --enable-vp9 \
    --enable-static \
    --disable-shared \
    --size-limit=16384x16384
  make -j"$LUMINA_BUILD_JOBS"
  make install
  popd >/dev/null
  record_mobile_codec_build "$prefix" "$build_key"
}

build_for_target() {
  local rust_target="$1"
  local sdk
  case "$rust_target" in
    aarch64-apple-ios)
      sdk=iphoneos
      ;;
    aarch64-apple-ios-sim)
      sdk=iphonesimulator
      ;;
    *)
      echo "unsupported libvpx target: $rust_target" >&2
      return 1
      ;;
  esac

  local prefix="$INSTALL_ROOT/$rust_target"
  local toolchain build_key
  toolchain="$(xcrun --sdk "$sdk" --show-sdk-path)
$(xcrun --sdk "$sdk" --show-sdk-build-version)
$(xcrun --sdk "$sdk" clang --version)"
  build_key="$(mobile_codec_build_key "$ROOT/scripts/build-libvpx-mobile.sh" "$VPX_ARCHIVE_SHA256" "$PATCH_SHA" "$rust_target" "$toolchain")"
  if [[ -f "$prefix/lib/libvpx.a" ]] && grep -Fxq "$build_key" "$prefix/.lumina-build-key" 2>/dev/null; then
    echo "==> libvpx already built for $rust_target"
    return 0
  fi

  local vpx_target
  case "$rust_target" in
    aarch64-apple-ios) vpx_target=arm64-darwin-gcc ;;
    aarch64-apple-ios-sim) vpx_target=arm64-iphonesimulator-gcc ;;
  esac

  echo "==> Building libvpx ${VPX_VERSION} for $rust_target ($vpx_target)..."
  local build_dir="$CODEC_WORK_DIR/build/$rust_target"
  mkdir -p "$build_dir"
  pushd "$build_dir" >/dev/null

  "$SRC_DIR/configure" \
    --target="$vpx_target" \
    --prefix="$prefix" \
    --disable-examples \
    --disable-unit-tests \
    --disable-tools \
    --disable-docs \
    --disable-install-bins \
    --enable-vp8 \
    --enable-vp9 \
    --enable-static \
    --disable-shared \
    --size-limit=16384x16384

  make -j"$LUMINA_BUILD_JOBS"
  make install
  popd >/dev/null
  record_mobile_codec_build "$prefix" "$build_key"
}

if [[ "$MOBILE_SCOPE" != "ios" ]]; then
  build_for_android_abi arm64-v8a
  build_for_android_abi x86_64
fi
# iOS targets need Apple's SDK tooling; skip them when xcrun is absent
# (e.g. the Linux CI Android job) instead of failing under set -e.
if [[ "$MOBILE_SCOPE" != "android" ]] && command -v xcrun >/dev/null 2>&1; then
  build_for_target aarch64-apple-ios
  build_for_target aarch64-apple-ios-sim
else
  echo "==> xcrun not found; skipping iOS libvpx targets"
fi
echo "==> libvpx mobile artifacts ready under $INSTALL_ROOT"
