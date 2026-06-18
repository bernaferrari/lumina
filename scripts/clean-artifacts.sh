#!/usr/bin/env bash
# Remove local build artifacts (safe to delete; everything rebuilds on demand).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

echo "==> Rust..."
if [[ -f rust/Cargo.toml ]]; then
  if [[ "${1:-}" == "--keep-release" ]]; then
    "$ROOT/scripts/prune-rust-target.sh" all
  else
    (cd rust && cargo clean)
  fi
fi

echo "==> Gradle..."
if [[ -f gradlew ]]; then
  ./gradlew clean --no-daemon
fi

echo "==> Local Gradle/Kotlin caches..."
rm -rf .gradle .kotlin build

echo "==> Done."
du -sh "$ROOT" 2>/dev/null || true