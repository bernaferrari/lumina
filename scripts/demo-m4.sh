#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

CERT_PATH="$ROOT/config/host-cert.der"
ANDROID_CERT="$ROOT/shared/engine/src/androidMain/assets/host-cert.der"
APK_PATH="$ROOT/app/android/build/outputs/apk/debug/android-debug.apk"
HOST_BIND="127.0.0.1:4433"

echo "==> Building Rust (mobile + desktop FFI)..."
chmod +x scripts/build-rust.sh scripts/build-rust-mobile.sh
./scripts/build-rust.sh release
./scripts/build-rust-mobile.sh release

if [[ ! -f "$CERT_PATH" ]]; then
  echo "==> Generating host TLS cert..."
  cargo run --release -p lumina-host-agent --manifest-path rust/Cargo.toml -- \
    --bind "$HOST_BIND" --fps 30 --cert-out "$CERT_PATH" &
  HOST_PID=$!
  trap 'kill "$HOST_PID" 2>/dev/null || true' EXIT
  sleep 2
  kill "$HOST_PID" 2>/dev/null || true
  trap - EXIT
fi

echo "==> Syncing cert to Android assets..."
cp "$CERT_PATH" "$ANDROID_CERT"

echo "==> Building Android debug APK..."
./gradlew :app:android:assembleDebug --no-daemon

if command -v adb >/dev/null 2>&1 && adb devices 2>/dev/null | rg -q 'device$'; then
  echo "==> Android device/emulator detected — setting up port forward..."
  adb reverse tcp:4433 tcp:4433 || true
  adb install -r "$APK_PATH" || true
  echo ""
  echo "    On the device: open LuminaFlex → tap \"Share This Device\" → approve screen capture."
  echo "    Desktop viewer connects to $HOST_BIND (adb reverse active)."
else
  echo ""
  echo "    Install the APK on an Android device on the same LAN:"
  echo "      $APK_PATH"
  echo "    Tap \"Share This Device\", then set config/default.yaml viewer.hostAddress to <device-ip>:4433"
fi

echo ""
echo "==> Launching Compose Desktop viewer..."
echo "    Session toolbar: collaboration cursors, audio toggle, clipboard, file transfer."
echo "    Connect to a discovered host or use localhost when adb reverse is active."

./gradlew :app:desktop:run --no-daemon