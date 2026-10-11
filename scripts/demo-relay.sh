#!/usr/bin/env bash
# Run the Rust relay and a host with independently paired device access.
set -euo pipefail
umask 077

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
source "$ROOT/scripts/native-build-env.sh"

HOST_BIND="${HOST_BIND:-127.0.0.1:4433}"
RELAY_PORT="${RELAY_PORT:-8080}"
RELAY_BIND_IP="${RELAY_BIND_IP:-127.0.0.1}"
RELAY_URL="${RELAY_URL:-http://127.0.0.1:${RELAY_PORT}}"
LUMINA_DEMO_DIR="${LUMINA_DEMO_DIR:-$HOME/.lumina/developer-relay}"
PLATFORM="$(uname -s)"
case "$PLATFORM" in
  Darwin|Linux) ;;
  *) echo "The local relay demo supports macOS and Linux." >&2; exit 1 ;;
esac
state() { python3 "$ROOT/scripts/demo-relay-state.py" "$1" "$LUMINA_DEMO_DIR" "$RELAY_URL" "$HOST_BIND" "$PLATFORM"; }
if [[ "${1:-}" != --private-state-locked ]]; then
  exec python3 "$ROOT/scripts/demo-relay-state.py" launch "$LUMINA_DEMO_DIR" "$RELAY_URL" "$HOST_BIND" "$PLATFORM"
fi
state prepare

HOST_BIN="$ROOT/rust/target/release/lumina-host-agent"
RELAY_BIN="$ROOT/rust/target/release/lumina-relay"
HOST_FEATURES=()
case "$PLATFORM" in
  Darwin) HOST_FEATURES=(--features macos-hw) ;;
  Linux)
    ./scripts/build-native-cpu-host.sh
    HOST_BIN="${LUMINA_CPU_STAGE:-$ROOT/build/native-cpu}/lumina-host-agent"
    ;;
esac
if [[ "$PLATFORM" != Linux ]]; then
  echo "==> Building host"
  cargo build --locked -j "$LUMINA_BUILD_JOBS" --release -p lumina-host-agent "${HOST_FEATURES[@]}" --manifest-path rust/Cargo.toml
fi
echo "==> Building Rust relay"
cargo build --locked -j "$LUMINA_BUILD_JOBS" --release -p lumina-relay --manifest-path rust/Cargo.toml

PIDS=()
cleanup() {
  trap - EXIT
  for pid in "${PIDS[@]}"; do kill "$pid" 2>/dev/null || true; done
  for pid in "${PIDS[@]}"; do wait "$pid" 2>/dev/null || true; done
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

echo "==> Starting relay at $RELAY_URL"
env -u RELAY_STATE_KEY RELAY_STATE_KEY_FILE="$LUMINA_DEMO_DIR/relay.key" \
  RELAY_DB_FILE="$LUMINA_DEMO_DIR/relay.db" \
  RELAY_DEVICES_FILE="$LUMINA_DEMO_DIR/unused-devices.json" \
  RELAY_ALLOW_OPEN_REGISTRATION=1 LUMINA_WEB_ROOT="$ROOT/app/web" RELAY_PORT="$RELAY_PORT" RELAY_BIND_IP="$RELAY_BIND_IP" \
  "$RELAY_BIN" >"$LUMINA_DEMO_DIR/relay.log" 2>&1 &
PIDS+=("$!")
RELAY_PID=${PIDS[0]}
ready=0
for _ in {1..30}; do
  if ! kill -0 "$RELAY_PID" 2>/dev/null; then break; fi
  if curl --fail --silent --max-time 1 "$RELAY_URL/health" >/dev/null && kill -0 "$RELAY_PID" 2>/dev/null; then ready=1; break; fi
  sleep 0.2
done
if [[ "$ready" != 1 ]]; then
  echo "The demo relay did not start. See $LUMINA_DEMO_DIR/relay.log" >&2
  exit 1
fi

curl --fail --silent --show-error --max-time 10 \
  -H 'Content-Type: application/json' --data-binary "@$LUMINA_DEMO_DIR/registration-request.json" \
  --output "$LUMINA_DEMO_DIR/registration-response.json" "$RELAY_URL/v1/devices/register"
DEVICE_ID="$(state registration)"

HOST_COMMAND=("$HOST_BIN")
if [[ "$PLATFORM" == Linux ]]; then
  HOST_COMMAND=("${LUMINA_CPU_STAGE:-$ROOT/build/native-cpu}/lumina-cpu-launch" "$HOST_BIN" --codec h264 --encoder cpu)
fi
HOST_AUTH=(--identity-dir "$LUMINA_DEMO_DIR/identity" --trust-store "$LUMINA_DEMO_DIR/device-trust.json" --cert-out "$LUMINA_DEMO_DIR/host-cert.der")
HOST_ROUTE=(--relay "$RELAY_URL" --relay-device-id "$DEVICE_ID" --relay-device-token-file "$LUMINA_DEMO_DIR/relay-token" --relay-routing-password-file "$LUMINA_DEMO_DIR/relay-routing-password")
if [[ ! -s "$LUMINA_DEMO_DIR/pairing.lumina" ]]; then
  if ! "${HOST_COMMAND[@]}" "${HOST_AUTH[@]}" "${HOST_ROUTE[@]}" \
    --export-pairing "$LUMINA_DEMO_DIR/pairing.lumina" --pairing-device-id demo-viewer \
    --pairing-device-name "Demo viewer" --advertise-address "$HOST_BIND" \
    >"$LUMINA_DEMO_DIR/pairing.log" 2>&1; then
    echo "The private invitation could not be created. See $LUMINA_DEMO_DIR/pairing.log" >&2
    exit 1
  fi
fi
state pairing
if ! "${HOST_COMMAND[@]}" "${HOST_AUTH[@]}" --check-pairing "$LUMINA_DEMO_DIR/pairing.lumina" >"$LUMINA_DEMO_DIR/pairing-check.log" 2>&1; then
  echo "The retained invitation is no longer authorized. See $LUMINA_DEMO_DIR/pairing-check.log" >&2
  exit 1
fi

(
  child=""
  retire_heartbeat() {
    trap - EXIT
    if [[ -n "$child" ]]; then
      kill "$child" 2>/dev/null || true
      wait "$child" 2>/dev/null || true
    fi
  }
  trap retire_heartbeat EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM
  while true; do
    curl --fail --silent --max-time 5 -H 'Content-Type: application/json' \
      --data-binary "@$LUMINA_DEMO_DIR/heartbeat-request.json" "$RELAY_URL/v1/devices/heartbeat" >/dev/null &
    child=$!
    wait "$child" || true
    child=""
    sleep 25 &
    child=$!
    wait "$child" || true
    child=""
  done
) &
PIDS+=("$!")

state prepare-host
echo "==> Starting paired host"
"${HOST_COMMAND[@]}" "${HOST_AUTH[@]}" "${HOST_ROUTE[@]}" --require-pairing \
  --bind "$HOST_BIND" --fps 60 --bitrate-kbps 12000 --no-nearby --on-disconnect none \
  --sharing-state "$LUMINA_DEMO_DIR/host-state.json" \
  >"$LUMINA_DEMO_DIR/host.log" 2>&1 &
HOST_PID=$!
PIDS+=("$HOST_PID")
ready=0
for _ in {1..50}; do
  if ! kill -0 "$HOST_PID" 2>/dev/null; then break; fi
  if LUMINA_DEMO_HOST_PID="$HOST_PID" state ready; then
    if kill -0 "$HOST_PID" 2>/dev/null; then ready=1; fi
    break
  else
    status=$?
    if [[ "$status" != 3 ]]; then break; fi
  fi
  sleep 0.1
done
if [[ "$ready" != 1 ]]; then
  echo "The demo host did not become ready. See $LUMINA_DEMO_DIR/host.log" >&2
  exit 1
fi

echo "Relay demo ready."
echo "Video starts when a viewer connects; readiness confirms the paired host listener."
echo "  Browser: $RELAY_URL/"
echo "  Private invitation: $LUMINA_DEMO_DIR/pairing.lumina"
echo "Paste the private invitation in Lumina, review the computer and permissions, then connect."
echo "Identity, device trust and relay registration are retained in $LUMINA_DEMO_DIR."
echo "Ctrl+C stops this demo's processes."
wait "$HOST_PID"
