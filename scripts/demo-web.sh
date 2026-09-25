#!/usr/bin/env bash
# LAN web demo with optional native forward-secret E2EE (gateway-native-fs).
# Usage:
#   ./scripts/demo-web.sh
#   DEVICE_PASSWORD=s3cret ./scripts/demo-web.sh   # host+gateway FS path
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

HOST_BIND="${HOST_BIND:-127.0.0.1:4433}"
WS_BIND="${WS_BIND:-0.0.0.0:8090}"
RELAY_PORT="${RELAY_PORT:-8080}"
CERT_PATH="${CERT_PATH:-config/host-cert.der}"
# When set, host and gateway share this credential for native X25519 FS E2EE.
DEVICE_PASSWORD="${DEVICE_PASSWORD:-${LUMINA_DEVICE_PASSWORD:-}}"

echo "==> Building Rust (host agent + web gateway)"
cargo build --release -p lumina-host-agent -p lumina-web-gateway --manifest-path rust/Cargo.toml

HOST_BIN="rust/target/release/lumina-host-agent"
GATEWAY_BIN="rust/target/release/lumina-web-gateway"

cleanup() {
  echo ""
  echo "==> Stopping demo processes"
  if jobs -p >/dev/null 2>&1; then
    # shellcheck disable=SC2046
    kill $(jobs -p) 2>/dev/null || true
  fi
}
trap cleanup EXIT INT TERM

HOST_EXTRA=()
if [[ -n "$DEVICE_PASSWORD" ]]; then
  # E2EE device password — never passed on argv (visible in `ps` output). It is
  # persisted in a 0600 file and read by the host via --device-password-file;
  # the gateway gets the same secret via LUMINA_DEVICE_PASSWORD env.
  LUMINA_DIR="${HOME}/.lumina"
  PASSWORD_FILE="${LUMINA_DIR}/demo-web-password"
  mkdir -p "$LUMINA_DIR"
  chmod 700 "$LUMINA_DIR"
  umask 077
  printf '%s\n' "$DEVICE_PASSWORD" > "$PASSWORD_FILE"
  chmod 600 "$PASSWORD_FILE"
  HOST_EXTRA+=(--device-password-file "$PASSWORD_FILE")
  export LUMINA_DEVICE_PASSWORD="$DEVICE_PASSWORD"
  echo "==> Native FS E2EE enabled (DEVICE_PASSWORD set; stored at ${PASSWORD_FILE})"
else
  echo "==> DEVICE_PASSWORD unset — browser uses password-derived E2EE (no FS)."
  echo "    Tip: DEVICE_PASSWORD=demo ./scripts/demo-web.sh for gateway-native-fs"
fi

echo "==> Starting host agent on ${HOST_BIND}"
"$HOST_BIN" --bind "$HOST_BIND" --fps 60 --bitrate-kbps 12000 "${HOST_EXTRA[@]}" &
sleep 1

echo "==> Starting web gateway (WS ${WS_BIND} -> QUIC ${HOST_BIND})"
# Gateway reads LUMINA_DEVICE_PASSWORD (exported above when set), never argv.
"$GATEWAY_BIN" --host "$HOST_BIND" --cert "$CERT_PATH" --ws-bind "$WS_BIND" &
sleep 1

echo "==> Serving web UI on http://127.0.0.1:${RELAY_PORT}"
LUMINA_WEB_ROOT="$ROOT/app/web" RELAY_PORT="$RELAY_PORT" python3 relay/relay-server.py &
sleep 1

echo ""
echo "Open http://127.0.0.1:${RELAY_PORT} in Chrome or Edge — Connect to 127.0.0.1"
if [[ -n "$DEVICE_PASSWORD" ]]; then
  echo "E2EE mode: gateway-native-fs (host↔gateway X25519 FS; browser gets decrypted frames)"
  echo "Advanced WS URL: ws://127.0.0.1:${WS_BIND##*:}"
else
  echo "E2EE mode: password-browser (set DEVICE_PASSWORD for native FS via gateway)"
fi
echo "Press Ctrl+C to stop."
wait
