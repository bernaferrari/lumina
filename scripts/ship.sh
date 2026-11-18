#!/usr/bin/env bash
#
# Lumina local build and verification gate.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

case "${1:-}" in
  -h|--help)
    echo "Usage: scripts/ship.sh  # Build and test the local checkout."
    exit 0
    ;;
  --publish)
    echo "This command only builds and tests. Push a reviewed commit explicitly." >&2
    exit 2
    ;;
  "") ;;
  *) echo "Unknown option: $1" >&2; exit 2 ;;
esac

if [[ -n "$(git status --porcelain)" ]]; then
  echo "The quality gate is checking a checkout with local changes." >&2
fi

echo "==> Source and hermetic script checks (includes check-docs.sh)"
bash scripts/check-source-artifacts.sh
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
