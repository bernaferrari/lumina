#!/usr/bin/env bash
# Build static libvpx for iOS device + simulator (used by env-libvpx-sys cross-compile).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
VPX_VERSION="${VPX_VERSION:-1.14.1}"
SRC_DIR="$ROOT/rust/vendor/libvpx-${VPX_VERSION}"
INSTALL_ROOT="$ROOT/rust/vendor/libvpx"
ARCHIVE="$ROOT/rust/vendor/libvpx-${VPX_VERSION}.tar.gz"
URL="https://github.com/webmproject/libvpx/archive/refs/tags/v${VPX_VERSION}.tar.gz"

mkdir -p "$ROOT/rust/vendor"

PATCH_FILE="$ROOT/scripts/patches/libvpx-arm64-iphonesimulator.patch"
PATCH_STAMP="$SRC_DIR/.lumina-arm64-sim-patched"

if [[ ! -d "$SRC_DIR" ]]; then
  echo "==> Downloading libvpx ${VPX_VERSION}..."
  curl -fsSL "$URL" -o "$ARCHIVE"
  tar -xzf "$ARCHIVE" -C "$ROOT/rust/vendor"
fi

if [[ ! -f "$PATCH_STAMP" ]]; then
  echo "==> Patching libvpx for arm64 iOS simulator..."
  patch -p1 -d "$SRC_DIR" < "$PATCH_FILE"
  touch "$PATCH_STAMP"
fi

build_for_target() {
  local rust_target="$1"
  local sdk min_flag
  case "$rust_target" in
    aarch64-apple-ios)
      sdk=iphoneos
      min_flag=-miphoneos-version-min=14.0
      ;;
    aarch64-apple-ios-sim)
      sdk=iphonesimulator
      min_flag=-mios-simulator-version-min=14.0
      ;;
    *)
      echo "unsupported libvpx target: $rust_target" >&2
      return 1
      ;;
  esac

  local prefix="$INSTALL_ROOT/$rust_target"
  if [[ -f "$prefix/lib/libvpx.a" ]]; then
    echo "==> libvpx already built for $rust_target"
    return 0
  fi

  local vpx_target
  case "$rust_target" in
    aarch64-apple-ios) vpx_target=arm64-darwin-gcc ;;
    aarch64-apple-ios-sim) vpx_target=arm64-iphonesimulator-gcc ;;
  esac

  echo "==> Building libvpx ${VPX_VERSION} for $rust_target ($vpx_target)..."
  local build_dir="$ROOT/rust/target/libvpx-build/$rust_target"
  rm -rf "$build_dir"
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

  make -j"$(sysctl -n hw.ncpu 2>/dev/null || echo 4)"
  make install
  popd >/dev/null
}

build_for_target aarch64-apple-ios
build_for_target aarch64-apple-ios-sim
echo "==> libvpx mobile artifacts ready under $INSTALL_ROOT"