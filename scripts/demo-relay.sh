#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

HOST_BIND="${HOST_BIND:-127.0.0.1:4433}"
RELAY_PORT="${RELAY_PORT:-8080}"
RELAY_URL="${RELAY_URL:-http://127.0.0.1:${RELAY_PORT}}"
CERT_PATH="${CERT_PATH:-config/host-cert.der}"
USE_RUST_RELAY="${USE_RUST_RELAY:-1}"

echo "==> Building Rust (host agent)"
cargo build --release -p lumina-host-agent --manifest-path rust/Cargo.toml

if [[ "$USE_RUST_RELAY" == "1" ]]; then
  echo "==> Building Rust relay"
  cargo build --release -p lumina-relay --manifest-path rust/Cargo.toml
  RELAY_BIN="rust/target/release/lumina-relay"
else
  RELAY_BIN=""
fi

HOST_BIN="rust/target/release/lumina-host-agent"

cleanup() {
  echo ""
  echo "==> Stopping demo processes"
  jobs -p 2>/dev/null | while read -r pid; do kill "$pid" 2>/dev/null || true; done
}
trap cleanup EXIT INT TERM

echo "==> Starting relay on ${RELAY_URL}"
if [[ "$USE_RUST_RELAY" == "1" ]]; then
  RELAY_DEVICES_FILE="$ROOT/relay/devices.json" \
    LUMINA_WEB_ROOT="$ROOT/app/web" \
    RELAY_PORT="$RELAY_PORT" \
    "$RELAY_BIN" &
else
  LUMINA_WEB_ROOT="$ROOT/app/web" RELAY_PORT="$RELAY_PORT" python3 relay/relay-server.py &
fi
sleep 1

HOST_CERT_B64=""
if [[ -f "$CERT_PATH" ]]; then
  HOST_CERT_B64=$(python3 -c "import base64, pathlib; print(base64.b64encode(pathlib.Path('$CERT_PATH').read_bytes()).decode())")
fi

echo "==> Registering relay device"
REG=$(curl -sf -X POST "${RELAY_URL}/v1/devices/register" \
  -H 'Content-Type: application/json' \
  -d "{\"name\":\"demo-host\",\"platform\":\"$(uname -s | tr '[:upper:]' '[:lower:]')\",\"hostCertB64\":\"${HOST_CERT_B64}\"}")
DEVICE_ID=$(echo "$REG" | python3 -c "import sys,json; print(json.load(sys.stdin)['deviceId'])")
PASSWORD=$(echo "$REG" | python3 -c "import sys,json; print(json.load(sys.stdin)['password'])")
TOKEN=$(echo "$REG" | python3 -c "import sys,json; print(json.load(sys.stdin)['token'])")

echo "    Device ID: ${DEVICE_ID}"
echo "    Password:  ${PASSWORD}"

(
  while true; do
    curl -sf -X POST "${RELAY_URL}/v1/devices/heartbeat" \
      -H 'Content-Type: application/json' \
      -d "{\"deviceId\":\"${DEVICE_ID}\",\"token\":\"${TOKEN}\"}" >/dev/null || true
    sleep 25
  done
) &

echo "==> Starting host agent (QUIC ${HOST_BIND} + relay WebRTC)"
"$HOST_BIN" \
  --bind "$HOST_BIND" \
  --relay "$RELAY_URL" \
  --relay-device-id "$DEVICE_ID" \
  --relay-device-token "$TOKEN" \
  --fps 60 \
  --bitrate-kbps 12000 \
  --cert-out "$CERT_PATH" &
sleep 2

VIEWER_URL="${RELAY_URL}/?device=${DEVICE_ID}&password=${PASSWORD}&connect=1"
echo ""
echo "Relay demo ready."
echo "  Web viewer:  ${VIEWER_URL}"
echo "  Native app:  connect to device ID ${DEVICE_ID} with password ${PASSWORD}"
if [[ "$USE_RUST_RELAY" == "1" ]]; then
  echo "  Relay:       lumina-relay (Rust)"
else
  echo "  Relay:       relay-server.py (set USE_RUST_RELAY=1 for Rust)"
fi
echo ""
echo "Press Ctrl+C to stop."
wait