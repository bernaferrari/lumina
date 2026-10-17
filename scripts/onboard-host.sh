#!/usr/bin/env bash
# One-shot host onboarding: generate cert, register with relay, write config snippet.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

RELAY_URL="${RELAY_URL:-http://127.0.0.1:8080}"
DEVICE_NAME="${DEVICE_NAME:-$(hostname -s 2>/dev/null || echo Lumina-Host)}"
PLATFORM="$(uname -s | tr '[:upper:]' '[:lower:]')"
CONFIG_PATH="${CONFIG_PATH:-config/local-host.json}"

echo "==> Ensure host certificate"
mkdir -p config
if [[ ! -f config/host-cert.der ]]; then
  cargo run -q -p lumina-host-agent -- --bind 127.0.0.1:0 --cert-out config/host-cert.der &
  PID=$!
  sleep 2
  kill "$PID" 2>/dev/null || true
  wait "$PID" 2>/dev/null || true
fi

HOST_CERT_B64=""
if [[ -f config/host-cert.der ]]; then
  HOST_CERT_B64="$(python3 -c 'import base64, pathlib; print(base64.b64encode(pathlib.Path("config/host-cert.der").read_bytes()).decode())')"
fi

# Device enrollment is closed by default: pass the relay's RELAY_REGISTRATION_TOKEN.
REGISTRATION_AUTH=()
if [[ -n "${RELAY_REGISTRATION_TOKEN:-}" ]]; then
  REGISTRATION_AUTH=(-H "Authorization: Bearer ${RELAY_REGISTRATION_TOKEN}")
fi
echo "==> Register device with relay at ${RELAY_URL}"
REGISTER_JSON="$(curl -fsS -X POST "${RELAY_URL}/v1/devices/register" ${REGISTRATION_AUTH[@]+"${REGISTRATION_AUTH[@]}"} \
  -H 'content-type: application/json' \
  -d "{\"name\":\"${DEVICE_NAME}\",\"platform\":\"${PLATFORM}\",\"hostCertB64\":\"${HOST_CERT_B64}\"}")"

python3 - <<'PY' "$REGISTER_JSON" "$RELAY_URL" "$CONFIG_PATH"
import json, pathlib, sys
reg = json.loads(sys.argv[1])
relay = sys.argv[2]
path = pathlib.Path(sys.argv[3])
path.parent.mkdir(parents=True, exist_ok=True)
snippet = {
    "connectivity": {
        "relayUrl": relay,
        "relayDeviceId": reg["deviceId"],
        "relayDevicePassword": reg.get("password"),
        "relayDeviceToken": reg.get("token"),
        "relayDeviceName": reg.get("name"),
        "stunUrls": ["stun:127.0.0.1:3478"],
        "turnUrl": "turn:127.0.0.1:3478",
        "turnUsername": "lumina",
        "turnCredential": "devturnsecret",
    },
    "viewer": {
        "hostCertPath": "config/host-cert.der",
    },
}
path.write_text(json.dumps(snippet, indent=2) + "\n")
print(f"Wrote onboarding config to {path}")
print(f"Device ID: {reg['deviceId']}")
if reg.get("password"):
    print(f"Password:  {reg['password']}")
PY

if [[ "$PLATFORM" == "linux" && -n "${WAYLAND_DISPLAY:-}" ]]; then
  echo ""
  echo "Hyprland uses direct screencopy; other Wayland desktops use the capture portal."
  echo "Run lumina-host-agent doctor inside your desktop session to inspect capture/input prerequisites."
  echo "See docs/omarchy-host.md for virtual input setup and current limitations."
fi

echo ""
echo "Next: merge ${CONFIG_PATH} into your Lumina config, then Start sharing from the app."
