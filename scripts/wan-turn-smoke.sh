#!/usr/bin/env bash
# Prove relay bootstrap advertises STUN + TURN (and optionally full iceServers).
# Requires a running relay with TURN_* env set (docker compose -f deploy/compose.yml up coturn lumina-relay).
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
  -d '{"name":"wan-turn-smoke","platform":"test"}')"
DEVICE_ID="$(printf '%s' "$REGISTER_JSON" | python3 -c 'import json,sys; print(json.load(sys.stdin)["deviceId"])')"
TOKEN="$(printf '%s' "$REGISTER_JSON" | python3 -c 'import json,sys; print(json.load(sys.stdin)["token"])')"

echo "==> GET /v1/bootstrap (authed)"
BOOT="$(curl -fsS "${RELAY_URL}/v1/bootstrap?device_id=${DEVICE_ID}" \
  -H "Authorization: Bearer ${TOKEN}")"
python3 - <<'PY' "$BOOT"
import json, sys
payload = json.loads(sys.argv[1])
servers = payload.get("iceServers") or []
if not servers:
    raise SystemExit("FAIL: iceServers missing from bootstrap")
has_turn = any(
    isinstance(entry.get("urls"), list)
    and any(str(url).startswith(("turn:", "turns:")) for url in entry["urls"])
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
    raise SystemExit("FAIL: no TURN entry in iceServers (is coturn running / TURN_URLS set?)")
turn_urls = payload.get("turnUrls") or []
if turn_urls and len(turn_urls) < 1:
    raise SystemExit("FAIL: turnUrls empty")
if payload.get("turnConfigured") is False:
    raise SystemExit("FAIL: turnConfigured=false")
mode = payload.get("turnCredentialMode") or "unknown"
user = payload.get("turnUsername") or ""
if mode == "rest" and ":" not in user:
    raise SystemExit(f"FAIL: REST mode username should be expiry:id, got {user!r}")
print(f"PASS: bootstrap iceServers STUN+TURN (turnUrls={len(turn_urls) or 'n/a'}, mode={mode}, turnConfigured={payload.get('turnConfigured')})")
PY

echo "==> verify-turn.sh path (connect response)"
if [[ -x scripts/verify-turn.sh ]]; then
  RELAY_URL="$RELAY_URL" ./scripts/verify-turn.sh
fi

echo "wan-turn-smoke OK"
