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

ensure_no_active_rust_builds() {
  # Deleting Cargo's output tree during a build corrupts that build. Refuse the
  # prune when Cargo holds one of its build-directory locks. The lsof check is
  # a fallback for the brief interval before a new Cargo process takes a lock.
  local locked=""
  if command -v python3 >/dev/null 2>&1; then
    if ! locked="$(python3 - "$TARGET_DIR" <<'PY'
import fcntl
import os
import pathlib
import sys

for path in pathlib.Path(sys.argv[1]).rglob(".cargo-lock"):
    descriptor = os.open(path, os.O_RDWR)
    try:
        fcntl.flock(descriptor, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError:
        print(path)
        sys.exit(2)
    finally:
        os.close(descriptor)
PY
)"; then
      echo "Refusing to prune rust/target while Cargo holds a build lock:" >&2
      echo "$locked" >&2
      echo "Wait for Cargo to finish, then run this command again." >&2
      exit 2
    fi
  fi

  if ! command -v lsof >/dev/null 2>&1; then
    return
  fi

  local active=""
  active="$({ lsof -a -d cwd -c cargo -c rustc 2>/dev/null || true; } \
    | awk -v root="$ROOT" 'NR > 1 && index($NF, root) == 1 { print $1 " (pid " $2 ")" }' \
    | sort -u)"
  if [[ -n "$active" ]]; then
    echo "Refusing to prune rust/target while a Rust build is active:" >&2
    echo "$active" >&2
    echo "Wait for Cargo to finish, then run this command again." >&2
    exit 2
  fi
}

# The selective prune takes and holds Cargo's debug profile lock itself.
if [[ "${1:-}" == old-tests ]]; then
  exec python3 "$ROOT/scripts/prune-old-rust-executables.py" "$TARGET_DIR/debug"
fi

ensure_no_active_rust_builds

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
    echo "Usage: $0 [mobile|incremental|dsym|old-tests|debug|light|all]"
    echo "  mobile       — iOS/Android cross-target dirs (~6GB) after jniLibs/xcframework copy"
    echo "  old-tests    — older duplicate test and example executables (keeps compiled libraries)"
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
