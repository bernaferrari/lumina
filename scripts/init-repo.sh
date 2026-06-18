#!/usr/bin/env bash
# Bootstrap local git for LuminaFlex (no remote required).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

if [[ ! -d .git ]]; then
  echo "==> git init"
  git init -b main
else
  echo "==> git repo exists — normalizing branch to main"
  git checkout -B main 2>/dev/null || git branch -M main
fi

chmod +x scripts/*.sh

echo "==> Web smoke tests"
node app/web/test/protocol.test.mjs
node app/web/test/crypto.test.mjs

echo "==> Rust + bindgen (first run may take several minutes)"
./scripts/build-rust.sh

echo "==> Kotlin compile check"
./gradlew :app:desktop:compileKotlinDesktop :app:android:assembleDebug --no-daemon

if ! git diff --quiet || ! git diff --cached --quiet || [[ -n "$(git ls-files --others --exclude-standard)" ]]; then
  echo "==> Initial commit"
  git add -A
  git commit -m "LuminaFlex: relay WebRTC web viewer, shared capture, E2EE, demos, CI"
fi

echo ""
echo "Local git ready on branch: $(git branch --show-current)"
echo "Latest commit: $(git log -1 --oneline)"
echo ""
echo "When you create a GitHub repo:"
echo "  gh repo create <name> --private --source=. --remote=origin --push"
echo "  # or:"
echo "  git remote add origin <url> && git push -u origin main"