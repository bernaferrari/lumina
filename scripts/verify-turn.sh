#!/usr/bin/env bash
# Smoke-test relay ICE server config includes STUN + TURN credentials.
set -euo pipefail

RELAY_URL="${RELAY_URL:-http://127.0.0.1:8080}"

# Device enrollment is closed by default: pass the relay's RELAY_REGISTRATION_TOKEN.
REGISTRATION_AUTH=()
if [[ -n "${RELAY_REGISTRATION_TOKEN:-}" ]]; then
  REGISTRATION_AUTH=(-H "Authorization: Bearer ${RELAY_REGISTRATION_TOKEN}")
fi
echo "==> Registering test device on ${RELAY_URL}"
REGISTER_JSON="$(curl -fsS -X POST "${RELAY_URL}/v1/devices/register" ${REGISTRATION_AUTH[@]+"${REGISTRATION_AUTH[@]}"} \
  -H 'content-type: application/json' \
  -d '{"name":"turn-verify","platform":"test"}')"
DEVICE_ID="$(printf '%s' "$REGISTER_JSON" | python3 -c 'import json,sys; print(json.load(sys.stdin)["deviceId"])')"
TOKEN="$(printf '%s' "$REGISTER_JSON" | python3 -c 'import json,sys; print(json.load(sys.stdin)["token"])')"
PASSWORD="$(printf '%s' "$REGISTER_JSON" | python3 -c 'import json,sys; print(json.load(sys.stdin)["password"])')"

echo "==> Connecting viewer session"
CONNECT_JSON="$(curl -fsS -X POST "${RELAY_URL}/v1/devices/connect" \
  -H 'content-type: application/json' \
  -H 'host: relay.test:8080' \
  -d "{\"deviceId\":\"${DEVICE_ID}\",\"password\":\"${PASSWORD}\"}")"

python3 - <<'PY' "$CONNECT_JSON"
import json, sys
payload = json.loads(sys.argv[1])
servers = payload.get("iceServers") or []
if not servers:
    raise SystemExit("FAIL: iceServers missing from connect response")
has_turn = any(
    isinstance(entry.get("urls"), list)
    and any(str(url).startswith("turn:") for url in entry["urls"])
    for entry in servers
)
has_stun = any(
    isinstance(entry.get("urls"), list)
    and any(str(url).startswith("stun:") for url in entry["urls"])
    for entry in servers
)
if not has_stun:
    raise SystemExit("FAIL: no STUN entry in iceServers")
if not has_turn:
    raise SystemExit("FAIL: no TURN entry in iceServers (is coturn running?)")
turn = next(e for e in servers if any(str(u).startswith("turn:") for u in e.get("urls", [])))
if not turn.get("username") or not turn.get("credential"):
    raise SystemExit("FAIL: TURN entry missing username/credential")
print("OK: iceServers include STUN + TURN with credentials")
# Print only the URLs: username/credential are live TURN secrets.
print(json.dumps([{"urls": e.get("urls")} for e in servers], indent=2))
PY

echo "==> TURN verify passed (device ${DEVICE_ID})"