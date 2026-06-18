#!/usr/bin/env bash
# Drop bulky rust/target subtrees that are safe to rebuild on demand.
# JNI libs and XCFramework outputs live under shared/engine/, not in target/.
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
  debug)
    prune_debug_profile
    ;;
  all)
    prune_incremental
    prune_mobile_cross_targets
    prune_debug_profile
    ;;
  *)
    echo "Usage: $0 [mobile|incremental|debug|all]"
    echo "  mobile       — iOS/Android cross-target dirs (~6GB) after jniLibs/xcframework copy"
    echo "  incremental  — cargo incremental caches (~1GB+)"
    echo "  debug        — entire target/debug tree (~7GB)"
    echo "  all          — incremental + mobile + debug (keeps target/release)"
    exit 1
    ;;
esac

after="$(du -sh "$TARGET_DIR" 2>/dev/null | cut -f1 || echo "?")"
echo "rust/target: $before → $after"