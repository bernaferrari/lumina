#!/usr/bin/env bash
# Full quality gate + commit + push (requires git remote).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

echo "==> Web tests"
node app/web/test/protocol.test.mjs
node app/web/test/crypto.test.mjs
node app/web/test/relay.test.mjs

echo "==> Rust build + bindgen"
chmod +x scripts/*.sh
./scripts/build-rust.sh

echo "==> Rust clippy + test"
cargo clippy --workspace --manifest-path rust/Cargo.toml -- -D warnings
cargo test --workspace --manifest-path rust/Cargo.toml

echo "==> Kotlin desktop tests + compile"
./gradlew :shared:domain:desktopTest \
  :shared:connectivity:desktopTest \
  :shared:engine:desktopTest \
  :app:desktop:compileKotlinDesktop \
  :app:android:assembleDebug \
  --no-daemon

if ! git diff --quiet || ! git diff --cached --quiet || [[ -n "$(git ls-files --others --exclude-standard)" ]]; then
  echo "==> Commit"
  git add -A
  git commit -m "LuminaFlex: relay WebRTC web viewer, shared capture, E2EE, demos, CI"
fi

if ! git remote get-url origin >/dev/null 2>&1; then
  echo ""
  echo "No git remote 'origin'. Add one, then re-run:"
  echo "  git remote add origin <url>"
  echo "  ./scripts/ship.sh"
  exit 1
fi

echo "==> Push"
git pull --rebase
bd dolt push 2>/dev/null || true
git push
git status

echo "Done."