#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

CERT_PATH="$ROOT/config/host-cert.der"
HOST_BIND="127.0.0.1:4433"

echo "==> Building Rust release..."
cargo build --release --manifest-path rust/Cargo.toml -p lumina-host-agent -p lumina-ffi

echo "==> Starting host agent (background)..."
cargo run --release -p lumina-host-agent --manifest-path rust/Cargo.toml -- \
  --bind "$HOST_BIND" --fps 60 --cert-out "$CERT_PATH" &
HOST_PID=$!
trap 'kill $HOST_PID 2>/dev/null || true' EXIT

sleep 2

if [[ ! -f "$CERT_PATH" ]]; then
  echo "Host cert not found at $CERT_PATH"
  exit 1
fi

echo "==> Launching Compose Desktop client..."
echo "    Connect to localhost — frames render on SessionScreen canvas."
echo "    Toolbar: display cycle, clipboard sync, file upload (config/default.yaml)."

./gradlew :app:desktop:run --no-daemon