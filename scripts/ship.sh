#!/usr/bin/env bash
#
# LuminaFlex quality gate (build + test). The gate NEVER mutates git history.
#
# Usage:
#   scripts/ship.sh                  # build + test only; refuses nothing, commits nothing.
#   scripts/ship.sh --publish        # after a green gate, commit (if dirty) + push to origin.
#   scripts/ship.sh --publish -m "msg"
#
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

PUBLISH=0
COMMIT_MESSAGE="LuminaFlex: quality gate publish"
while [[ $# -gt 0 ]]; do
  case "$1" in
    --publish) PUBLISH=1 ;;
    -m|--message) COMMIT_MESSAGE="${2:?--message requires a value}"; shift ;;
    -h|--help)
      sed -n '2,11p' "$0"
      exit 0
      ;;
    *) echo "Unknown option: $1" >&2; exit 2 ;;
  esac
  shift
done

# --- Dirty-tree advisory (the gate tests the working tree as-is and never auto-commits) ---
if ! git diff --quiet || ! git diff --cached --quiet; then
  echo "Warning: working tree has staged/unstaged changes." >&2
  echo "         The gate builds/tests the current tree and will NOT commit or push." >&2
  echo "         Re-run with --publish after a green gate to commit + push." >&2
fi
if [[ -n "$(git ls-files --others --exclude-standard)" ]]; then
  echo "Warning: untracked files present — built as part of the working tree, not auto-committed." >&2
fi

echo "==> Web tests"
node app/web/test/protocol.test.mjs
node app/web/test/crypto.test.mjs
node app/web/test/relay.test.mjs
node app/web/test/control.test.mjs

echo "==> Rust build + bindgen"
chmod +x scripts/*.sh
./scripts/build-rust.sh

echo "==> Rust clippy + test"
cargo clippy --workspace --manifest-path rust/Cargo.toml -- -D warnings
cargo test --workspace --manifest-path rust/Cargo.toml

echo "==> Kotlin style (ktlint when plugin present; otherwise spotless-free compile gate)"
if ./gradlew tasks --all --no-daemon 2>/dev/null | grep -q ktlintCheck; then
  ./gradlew ktlintCheck --no-daemon
else
  echo "    (ktlint not configured; skipping — compile/tests below enforce basics)"
fi

echo "==> Kotlin desktop tests + compile"
./gradlew :shared:domain:desktopTest \
  :shared:connectivity:desktopTest \
  :shared:engine:desktopTest \
  :shared:ui:desktopTest \
  :shared:plugins:desktopTest \
  :app:desktop:compileKotlinDesktop \
  :app:android:assembleDebug \
  --no-daemon

echo "==> Quality gate passed."

if [[ "$PUBLISH" -eq 0 ]]; then
  echo "Gate green. To commit + push, re-run: scripts/ship.sh --publish"
  exit 0
fi

# --- Opt-in publish (only reached with --publish, after a fully green gate) ---
if ! git remote get-url origin >/dev/null 2>&1; then
  echo "" >&2
  echo "No git remote 'origin'. Add one, then re-run:" >&2
  echo "  git remote add origin <url>" >&2
  echo "  scripts/ship.sh --publish" >&2
  exit 1
fi

echo "==> Publish"
git add -A
if ! git diff --cached --quiet; then
  git commit -m "$COMMIT_MESSAGE"
fi

git pull --rebase
bd dolt push 2>/dev/null || true
git push
git status

echo "Done."
