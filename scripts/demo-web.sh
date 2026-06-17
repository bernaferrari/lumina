#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

HOST_BIND="${HOST_BIND:-127.0.0.1:4433}"
WS_BIND="${WS_BIND:-0.0.0.0:8090}"
RELAY_PORT="${RELAY_PORT:-8080}"
CERT_PATH="${CERT_PATH:-config/host-cert.der}"

echo "==> Building Rust (host agent + web gateway)"
cargo build --release -p lumina-host-agent -p lumina-web-gateway --manifest-path rust/Cargo.toml

HOST_BIN="rust/target/release/lumina-host-agent"
GATEWAY_BIN="rust/target/release/lumina-web-gateway"

cleanup() {
  echo ""
  echo "==> Stopping demo processes"
  if jobs -p >/dev/null 2>&1; then
    kill $(jobs -p) 2>/dev/null || true
  fi
}
trap cleanup EXIT INT TERM

echo "==> Starting host agent on ${HOST_BIND}"
"$HOST_BIN" --bind "$HOST_BIND" --fps 60 --bitrate-kbps 12000 &
sleep 1

echo "==> Starting web gateway (WS ${WS_BIND} -> QUIC ${HOST_BIND})"
"$GATEWAY_BIN" --host "$HOST_BIND" --cert "$CERT_PATH" --ws-bind "$WS_BIND" &
sleep 1

echo "==> Serving web UI on http://127.0.0.1:${RELAY_PORT}"
LUMINA_WEB_ROOT="$ROOT/app/web" RELAY_PORT="$RELAY_PORT" python3 relay/relay-server.py &
sleep 1

echo ""
echo "Open http://127.0.0.1:${RELAY_PORT} in Chrome or Edge — click Connect (host: 127.0.0.1)."
echo "One-click toolbar access: load unpacked extension from app/web/extension (see /install.html)."
echo "Press Ctrl+C to stop."
wait