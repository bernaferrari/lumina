#!/usr/bin/env bash
#
# Lumina quality gate (build + test). The gate NEVER mutates git history.
#
# Usage:
#   scripts/ship.sh                  # build + test only; refuses nothing, commits nothing.
#   scripts/ship.sh --publish        # after a green gate, commit tracked changes (if any) + push to origin.
#   scripts/ship.sh --publish -m "msg"
#
# --publish stages tracked modifications and deletions only (git add -u).
# Untracked files are never committed; add them yourself before publishing.
#
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

PUBLISH=0
COMMIT_MESSAGE="Lumina: quality gate publish"
while [[ $# -gt 0 ]]; do
  case "$1" in
    --publish) PUBLISH=1 ;;
    -m|--message) COMMIT_MESSAGE="${2:?--message requires a value}"; shift ;;
    -h|--help)
      sed -n '2,12p' "$0"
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
  echo "         Re-run with --publish after a green gate to commit tracked changes + push." >&2
fi
if [[ -n "$(git ls-files --others --exclude-standard)" ]]; then
  echo "Warning: untracked files present — built as part of the working tree, never auto-committed" >&2
  echo "         (not even with --publish). git add them explicitly if they belong in the commit." >&2
fi

echo "==> Source, documentation and hermetic script checks"
bash scripts/check-source-artifacts.sh
./scripts/check-docs.sh
python3 scripts/test-workflows.py

echo "==> Web tests"
for test_file in app/web/test/*.test.mjs; do
  node "$test_file"
done

echo "==> Rust build + bindgen"
./scripts/build-rust.sh

echo "==> Rust clippy + test"
cargo fmt --all --manifest-path rust/Cargo.toml -- --check
cargo clippy --workspace --manifest-path rust/Cargo.toml -- -D warnings
cargo deny --manifest-path rust/Cargo.toml check
cargo test --workspace --manifest-path rust/Cargo.toml

echo "==> Kotlin style"
if ./gradlew tasks --all --no-daemon 2>/dev/null | grep -q ktlintCheck; then
  ./gradlew ktlintCheck --no-daemon
else
  echo "ktlintCheck is not configured; refusing an incomplete release gate" >&2
  exit 1
fi

echo "==> Kotlin desktop tests + compile"
./scripts/check-android-jni.sh
./gradlew :host-agent:test \
  :shared:domain:desktopTest \
  :app:desktop:desktopTest \
  :shared:connectivity:desktopTest \
  :shared:engine:desktopTest \
  :shared:network:desktopTest \
  :shared:eventlog:desktopTest \
  :shared:ui:desktopTest \
  :shared:plugins:desktopTest \
  :shared:domain:testAndroidHostTest \
  :shared:connectivity:testAndroidHostTest \
  :shared:engine:testAndroidHostTest \
  :shared:network:testAndroidHostTest \
  :shared:eventlog:testAndroidHostTest \
  :shared:ui:testAndroidHostTest \
  :shared:plugins:testAndroidHostTest \
  :app:desktop:compileKotlinDesktop \
  :app:android:assembleDebug \
  --no-daemon
./scripts/check-android-apk.sh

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

echo "==> Publish (tracked changes only)"
git add -u
if ! git diff --cached --quiet; then
  git commit -m "$COMMIT_MESSAGE"
fi
if [[ -n "$(git ls-files --others --exclude-standard)" ]]; then
  echo "Note: untracked files were left out of the commit:" >&2
  git ls-files --others --exclude-standard >&2
fi

git pull --rebase
bd dolt push 2>/dev/null || true
git push
git status

echo "Done."
