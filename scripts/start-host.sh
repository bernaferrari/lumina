#!/usr/bin/env bash
# Share this screen with a private pairing profile and optional local gateway.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
HOST_BIND="${HOST_BIND:-0.0.0.0:4433}"
WS_BIND="${WS_BIND:-127.0.0.1:8090}"
FPS="${FPS:-60}"
BITRATE="${BITRATE:-12000}"
WITH_GATEWAY="${WITH_GATEWAY:-1}"
LUMINA_SHARING_DIR="${LUMINA_SHARING_DIR:-$HOME/.lumina/developer-share}"
HOST_BIN="$ROOT/rust/target/release/lumina-host-agent"
GATEWAY_BIN="$ROOT/rust/target/release/lumina-web-gateway"
HOST_FEATURES=()
case "$(uname -s)" in
  Darwin) HOST_FEATURES=(--features macos-hw) ;;
  Linux)
    ./scripts/build-native-cpu-host.sh
    HOST_BIN="${LUMINA_CPU_STAGE:-$ROOT/build/native-cpu}/lumina-host-agent"
    ;;
  MINGW*|MSYS*|CYGWIN*) HOST_FEATURES=(--features windows-hw); HOST_BIN+=.exe; GATEWAY_BIN+=.exe ;;
esac
if [[ "$(uname -s)" != Linux ]]; then
  cargo build --locked -j2 --release -p lumina-host-agent "${HOST_FEATURES[@]}" --manifest-path rust/Cargo.toml
fi
if [[ "$WITH_GATEWAY" == 1 ]]; then
  cargo build --locked -j2 --release -p lumina-web-gateway --manifest-path rust/Cargo.toml
fi
HOST_COMMAND=("$HOST_BIN")
if [[ "$(uname -s)" == Linux ]]; then
  HOST_COMMAND=("${LUMINA_CPU_STAGE:-$ROOT/build/native-cpu}/lumina-cpu-launch" "$HOST_BIN" --codec h264 --encoder cpu)
fi
source "$ROOT/scripts/prepare-host-pairing.sh"
prepare_host_pairing
cleanup() { jobs -p | xargs kill 2>/dev/null || true; }
trap cleanup EXIT INT TERM
echo "Import the private pairing profile in Lumina: $PAIRING_FILE"
"${HOST_COMMAND[@]}" "${HOST_AUTH[@]}" --bind "$HOST_BIND" --fps "$FPS" --bitrate-kbps "$BITRATE" &
sleep 1
if [[ "$WITH_GATEWAY" == 1 ]]; then
  # The gateway generates an access token (or reads LUMINA_GATEWAY_ACCESS_TOKEN /
  # LUMINA_GATEWAY_ACCESS_TOKEN_FILE) and prints a viewer URL carrying it.
  "$GATEWAY_BIN" --pairing-file "$PAIRING_FILE" --ws-bind "$WS_BIND" &
  echo "Trusted local browser gateway: $WS_BIND. Open the viewer URL it prints (\"Open the Lumina web viewer: ...\")."
fi
echo "Sharing is running. Ctrl+C to stop."
wait
