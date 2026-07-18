#!/usr/bin/env bash
# Double-click / run to share this screen on the LAN (optional web gateway).
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
export PATH="$DIR/bin:$PATH"
HOST_BIND="${HOST_BIND:-0.0.0.0:4433}"
WS_BIND="${WS_BIND:-0.0.0.0:8090}"
DEVICE_PASSWORD="${DEVICE_PASSWORD:-${LUMINA_DEVICE_PASSWORD:-}}"
FPS="${FPS:-60}"
BITRATE="${BITRATE:-12000}"

cleanup() { jobs -p | xargs kill 2>/dev/null || true; }
trap cleanup EXIT INT TERM

EXTRA=()
if [[ -n "$DEVICE_PASSWORD" ]]; then
  EXTRA+=(--device-password "$DEVICE_PASSWORD")
  echo "E2EE device password set (gateway native FS enabled when gateway starts)"
fi

echo "Starting Lumina host on ${HOST_BIND}…"
lumina-host-agent --bind "$HOST_BIND" --fps "$FPS" --bitrate-kbps "$BITRATE" "${EXTRA[@]}" &
sleep 1

if [[ -x "$DIR/bin/lumina-web-gateway" ]]; then
  GW_EXTRA=()
  [[ -n "$DEVICE_PASSWORD" ]] && GW_EXTRA+=(--device-password "$DEVICE_PASSWORD")
  echo "Starting web gateway on ${WS_BIND}…"
  lumina-web-gateway --host "127.0.0.1:${HOST_BIND##*:}" --ws-bind "$WS_BIND" "${GW_EXTRA[@]}" &
  echo "Browser: open the web viewer and connect to 127.0.0.1 (ws ${WS_BIND})"
fi

echo "Host running. Ctrl+C to stop."
wait
