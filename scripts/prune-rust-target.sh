#!/usr/bin/env bash
# Drop bulky rust/target subtrees that are safe to rebuild on demand.
# JNI libs and XCFramework outputs live under shared/engine/, not in target/.
#
# Typical reclaim on a fat laptop tree:
#   incremental  ~1–3GB
#   dsym         hundreds of MB of macOS debug bundles
#   debug        entire target/debug (multi-GB)
#   mobile       cross-compile targets after jniLibs/xcframework copy
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TARGET_DIR="$ROOT/rust/target"

if [[ ! -d "$TARGET_DIR" ]]; then
  echo "No rust/target directory."
  exit 0
fi

before="$(du -sh "$TARGET_DIR" 2>/dev/null | cut -f1 || echo "?")"

prune_mobile_cross_targets() {
  echo "==> Pruning mobile cross-compile targets..."
  local removed=0
  for dir in \
    aarch64-apple-ios \
    aarch64-apple-ios-sim \
    x86_64-apple-ios \
    aarch64-linux-android \
    armv7-linux-androideabi \
    x86_64-linux-android \
    i686-linux-android; do
    if [[ -d "$TARGET_DIR/$dir" ]]; then
      echo "    rm -rf target/$dir"
      rm -rf "$TARGET_DIR/$dir"
      removed=1
    fi
  done
  if [[ "$removed" -eq 0 ]]; then
    echo "    (none present)"
  fi
}

prune_incremental() {
  echo "==> Pruning incremental caches..."
  local count=0
  while IFS= read -r -d '' dir; do
    echo "    rm -rf ${dir#$ROOT/}"
    rm -rf "$dir"
    count=$((count + 1))
  done < <(find "$TARGET_DIR" -type d -name incremental -print0 2>/dev/null)
  if [[ "$count" -eq 0 ]]; then
    echo "    (none present)"
  fi
}

prune_dsym() {
  echo "==> Pruning .dSYM bundles (debug symbols; rebuild on next link)..."
  local count=0
  while IFS= read -r -d '' dir; do
    rm -rf "$dir"
    count=$((count + 1))
  done < <(find "$TARGET_DIR" -type d -name '*.dSYM' -print0 2>/dev/null)
  if [[ "$count" -eq 0 ]]; then
    echo "    (none present)"
  else
    echo "    removed $count .dSYM bundle(s)"
  fi
}

prune_debug_profile() {
  echo "==> Pruning target/debug (desktop dev artifacts)..."
  if [[ -d "$TARGET_DIR/debug" ]]; then
    rm -rf "$TARGET_DIR/debug"
  else
    echo "    (not present)"
  fi
}

MODE="${1:-mobile}"
case "$MODE" in
  mobile)
    prune_mobile_cross_targets
    ;;
  incremental)
    prune_incremental
    ;;
  dsym)
    prune_dsym
    ;;
  debug)
    prune_debug_profile
    ;;
  light)
    # Keep compiled deps/bins; drop caches that grow without bound.
    prune_incremental
    prune_dsym
    ;;
  all)
    prune_incremental
    prune_dsym
    prune_mobile_cross_targets
    prune_debug_profile
    ;;
  *)
    echo "Usage: $0 [mobile|incremental|dsym|debug|light|all]"
    echo "  mobile       — iOS/Android cross-target dirs (~6GB) after jniLibs/xcframework copy"
    echo "  incremental  — cargo incremental caches (~1–3GB)"
    echo "  dsym         — macOS .dSYM debug bundles"
    echo "  debug        — entire target/debug tree (~7GB)"
    echo "  light        — incremental + dsym (keeps bins/deps)"
    echo "  all          — incremental + dsym + mobile + debug (keeps target/release)"
    exit 1
    ;;
esac

after="$(du -sh "$TARGET_DIR" 2>/dev/null | cut -f1 || echo "?")"
echo "rust/target: $before → $after"