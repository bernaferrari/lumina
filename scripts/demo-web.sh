#!/usr/bin/env bash
# Local web viewer demo through the private paired host gateway.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
HOST_BIND="${HOST_BIND:-127.0.0.1:4433}"
WS_BIND="${WS_BIND:-127.0.0.1:8090}"
RELAY_PORT="${RELAY_PORT:-8080}"
LUMINA_SHARING_DIR="${LUMINA_SHARING_DIR:-$HOME/.lumina/developer-web}"
cleanup() { jobs -p | xargs kill 2>/dev/null || true; }
trap cleanup EXIT INT TERM
LUMINA_GATEWAY_VIEWER_URL="${LUMINA_GATEWAY_VIEWER_URL:-http://127.0.0.1:${RELAY_PORT}/}"
HOST_BIND="$HOST_BIND" WS_BIND="$WS_BIND" LUMINA_SHARING_DIR="$LUMINA_SHARING_DIR" WITH_GATEWAY=1 \
  LUMINA_GATEWAY_VIEWER_URL="$LUMINA_GATEWAY_VIEWER_URL" ./scripts/start-host.sh &
# The viewer connects directly to the paired Rust gateway above; it only needs
# a loopback static file server, not a separate registration/signaling relay.
python3 -m http.server "$RELAY_PORT" --bind 127.0.0.1 --directory "$ROOT/app/web" &
echo "Once the host finishes building, open the URL printed by the gateway"
echo "(\"Open the Lumina web viewer: ${LUMINA_GATEWAY_VIEWER_URL}#gateway=...\"). It carries the gateway address and access token."
echo "This trusted gateway decrypts the native stream for the browser. Ctrl+C to stop."
wait
