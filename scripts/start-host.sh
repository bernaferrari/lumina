#!/usr/bin/env bash
# One-click Lumina host — share this screen on your LAN.
# Optional native FS web path:
#   DEVICE_PASSWORD=s3cret ./scripts/start-host.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

HOST_BIND="${HOST_BIND:-0.0.0.0:4433}"
WS_BIND="${WS_BIND:-0.0.0.0:8090}"
CERT_PATH="${CERT_PATH:-config/host-cert.der}"
HOST_ID="${HOST_ID:-$(hostname -s 2>/dev/null || hostname)}"
FPS="${FPS:-60}"
BITRATE="${BITRATE:-12000}"
WITH_GATEWAY="${WITH_GATEWAY:-1}"
DEVICE_PASSWORD="${DEVICE_PASSWORD:-${LUMINA_DEVICE_PASSWORD:-}}"

echo "==> Building Rust host agent"
cargo build --release -p lumina-host-agent --manifest-path rust/Cargo.toml

HOST_BIN="rust/target/release/lumina-host-agent"
GATEWAY_BIN="rust/target/release/lumina-web-gateway"

if [[ "$(uname -s)" == "Linux" ]]; then
  echo "==> Checking Linux desktop prerequisites"
  "$HOST_BIN" --doctor
fi

cleanup() {
  echo ""
  echo "==> Stopping Lumina host"
  if jobs -p >/dev/null 2>&1; then
    # shellcheck disable=SC2046
    kill $(jobs -p) 2>/dev/null || true
  fi
}
trap cleanup EXIT INT TERM

MOQ_EXTRA=()
if [[ -n "${MOQ_RELAY_URL:-}" ]]; then
  MOQ_EXTRA=(--moq-relay "$MOQ_RELAY_URL")
  echo "==> MOQ publisher enabled (${MOQ_RELAY_URL})"
fi

HOST_EXTRA=()
if [[ -n "$DEVICE_PASSWORD" ]]; then
  # E2EE device password — never passed on argv (visible in `ps` output). It is
  # persisted in a 0600 file and read by the host via --device-password-file;
  # the gateway gets the same secret via LUMINA_DEVICE_PASSWORD env.
  LUMINA_DIR="${HOME}/.lumina"
  PASSWORD_FILE="${LUMINA_DIR}/start-host-password"
  mkdir -p "$LUMINA_DIR"
  chmod 700 "$LUMINA_DIR"
  umask 077
  printf '%s\n' "$DEVICE_PASSWORD" > "$PASSWORD_FILE"
  chmod 600 "$PASSWORD_FILE"
  HOST_EXTRA+=(--device-password-file "$PASSWORD_FILE")
  export LUMINA_DEVICE_PASSWORD="$DEVICE_PASSWORD"
  echo "==> Host E2EE credential set (native FS for gateway viewers)"
fi

echo "==> Starting host agent on ${HOST_BIND} (id: ${HOST_ID})"
"$HOST_BIN" \
  --bind "$HOST_BIND" \
  --host-id "$HOST_ID" \
  --fps "$FPS" \
  --bitrate-kbps "$BITRATE" \
  "${HOST_EXTRA[@]}" \
  "${MOQ_EXTRA[@]}" &
sleep 1

if [[ "$WITH_GATEWAY" == "1" ]]; then
  echo "==> Building web gateway"
  cargo build --release -p lumina-web-gateway --manifest-path rust/Cargo.toml
  # Gateway reads LUMINA_DEVICE_PASSWORD (exported above when set), never argv.
  echo "==> Starting web gateway (WS ${WS_BIND} -> QUIC ${HOST_BIND})"
  "$GATEWAY_BIN" \
    --host "127.0.0.1:${HOST_BIND##*:}" \
    --cert "$CERT_PATH" \
    --ws-bind "$WS_BIND" \
  sleep 1
fi

LAN_IP="$(ipconfig getifaddr en0 2>/dev/null || hostname -I 2>/dev/null | awk '{print $1}' || echo "your-ip")"
echo ""
echo "Lumina host is running."
echo "  Native app: connect to ${LAN_IP}:${HOST_BIND##*:}"
if [[ "$WITH_GATEWAY" == "1" ]]; then
  echo "  Web browser: ws://${LAN_IP}:${WS_BIND##*:} (or ./scripts/demo-web.sh for full UI)"
  if [[ -n "$DEVICE_PASSWORD" ]]; then
    echo "  E2EE: gateway-native-fs (pass same DEVICE_PASSWORD to gateway — already set)"
  else
    echo "  Tip: DEVICE_PASSWORD=… $0 for forward-secret host↔gateway web path"
  fi
fi
echo ""
echo "Press Ctrl+C to stop."
wait
