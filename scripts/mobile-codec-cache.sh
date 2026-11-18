#!/usr/bin/env bash
# Shared by the two pinned mobile codec builds.

mobile_codec_sha256() {
  shasum -a 256 "$@" | awk '{ print $1 }'
}

prepare_mobile_codec_source() {
  local name="$1" version="$2" sha256="$3" url="$4"
  local archive="$ROOT/rust/vendor/$name-$version.tar.gz"
  if [[ ! "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ || ! "$sha256" =~ ^[0-9a-f]{64}$ ]]; then
    echo "error: $name needs a release version and a pinned SHA-256" >&2
    return 2
  fi
  mkdir -p "$ROOT/rust/vendor"
  CODEC_WORK_DIR="$(mktemp -d "$ROOT/rust/vendor/.lumina-$name.XXXXXX")"
  trap 'rm -rf -- "$CODEC_WORK_DIR"' EXIT
  if [[ ! -f "$archive" ]]; then
    local download="$CODEC_WORK_DIR/$name.tar.gz"
    curl --fail --silent --show-error --location --proto '=https' "$url" -o "$download"
    if [[ "$(mobile_codec_sha256 "$download")" != "$sha256" ]]; then
      echo "error: SHA-256 mismatch for downloaded $name $version" >&2
      return 1
    fi
    mv -f "$download" "$archive"
  fi
  # Snapshot the archive so the bytes verified below are the ones tar reads.
  cp "$archive" "$CODEC_WORK_DIR/archive.tar.gz"
  if [[ "$(mobile_codec_sha256 "$CODEC_WORK_DIR/archive.tar.gz")" != "$sha256" ]]; then
    echo "error: SHA-256 mismatch for $archive" >&2
    return 1
  fi
  tar -xzf "$CODEC_WORK_DIR/archive.tar.gz" -C "$CODEC_WORK_DIR"
  SRC_DIR="$CODEC_WORK_DIR/$name-$version"
}

mobile_codec_build_key() {
  local recipe="$1" archive_sha="$2" patch_sha="$3" target="$4" toolchain="$5"
  {
    printf '%s\n' "$archive_sha" "$patch_sha" "$target" "$toolchain"
    mobile_codec_sha256 "$recipe" "$ROOT/scripts/mobile-codec-cache.sh"
    printf '%s\n' "${CC-}" "${CXX-}" "${CFLAGS-}" "${CPPFLAGS-}" "${CXXFLAGS-}" "${LDFLAGS-}" \
      "${AR-}" "${AS-}" "${RANLIB-}" "${CMAKE_ARGS-}" "${SDKROOT-}"
  } | mobile_codec_sha256
}

record_mobile_codec_build() {
  local prefix="$1" key="$2"
  local stamp
  stamp="$(mktemp "$prefix/.lumina-build-key.XXXXXX")"
  printf '%s\n' "$key" > "$stamp"
  mv -f "$stamp" "$prefix/.lumina-build-key"
}
