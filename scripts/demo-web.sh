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
HOST_BIND="$HOST_BIND" WS_BIND="$WS_BIND" LUMINA_SHARING_DIR="$LUMINA_SHARING_DIR" WITH_GATEWAY=1 ./scripts/start-host.sh &
LUMINA_WEB_ROOT="$ROOT/app/web" RELAY_PORT="$RELAY_PORT" python3 relay/relay-server.py &
echo "Open http://127.0.0.1:${RELAY_PORT} once the host finishes building."
echo "In Advanced settings, use ws://127.0.0.1:${WS_BIND##*:}. The local gateway authenticates its private pairing file."
echo "This trusted gateway decrypts the native stream for the browser. Ctrl+C to stop."
wait
