#!/usr/bin/env bash
# Relay health smoke: bootstrap TURN REST, optional gateway FS, timed hold.
#
# Local (compose):
#   docker compose -f deploy/compose.yml up -d coturn lumina-relay
#   ./scripts/wan-soak.sh
#
# Prod-like:
#   RELAY_URL=https://relay.example.com RUN_GATEWAY_FS=0 ./scripts/wan-soak.sh
#
# Full checklist: docs/WAN_SOAK.md
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

RELAY_URL="${RELAY_URL:-http://127.0.0.1:8080}"
SOAK_SECS="${SOAK_SECS:-30}"
RUN_GATEWAY_FS="${RUN_GATEWAY_FS:-1}"
RUN_TURN="${RUN_TURN:-1}"

PASS=0
FAIL=0
note() { printf '  · %s\n' "$*"; }
ok() { echo "PASS: $*"; PASS=$((PASS + 1)); }
bad() { echo "FAIL: $*"; FAIL=$((FAIL + 1)); }

echo "==> Relay health smoke against ${RELAY_URL} (hold ${SOAK_SECS}s)"

RELAY_UP=0
echo "==> 1. Relay health"
if curl -fsS --max-time 5 "${RELAY_URL}/health" 2>/dev/null | grep -q '"ok"'; then
  ok "GET /health"
  RELAY_UP=1
else
  bad "GET /health unreachable — start relay (docker compose -f deploy/compose.yml up -d coturn lumina-relay)"
  note "TURN/hold steps will be skipped; gateway-fs still runs if enabled"
fi

if [[ "$RUN_TURN" == "1" && "$RELAY_UP" == "1" ]]; then
  echo "==> 2. TURN bootstrap (REST creds)"
  if [[ -x scripts/wan-turn-smoke.sh ]]; then
    if RELAY_URL="$RELAY_URL" ./scripts/wan-turn-smoke.sh; then
      ok "wan-turn-smoke"
    else
      bad "wan-turn-smoke"
    fi
  else
    bad "scripts/wan-turn-smoke.sh missing"
  fi
elif [[ "$RUN_TURN" == "1" ]]; then
  note "skip TURN (relay down)"
fi

if [[ "$RUN_GATEWAY_FS" == "1" ]]; then
  echo "==> 3. Gateway native FS E2EE (LAN path)"
  if [[ -x scripts/gateway-fs-smoke.sh ]]; then
    if ./scripts/gateway-fs-smoke.sh; then
      ok "gateway-fs-smoke"
    else
      bad "gateway-fs-smoke"
    fi
  else
    bad "scripts/gateway-fs-smoke.sh missing"
  fi
fi

if [[ "$RELAY_UP" == "1" ]]; then
  echo "==> 4. Soak hold (${SOAK_SECS}s) — re-probe health"
  START="$(date +%s)"
  HOLD_OK=1
  while true; do
    NOW="$(date +%s)"
    ELAPSED=$((NOW - START))
    if (( ELAPSED >= SOAK_SECS )); then
      break
    fi
    if ! curl -fsS --max-time 3 "${RELAY_URL}/health" >/dev/null 2>&1; then
      bad "health dropped at t=${ELAPSED}s"
      HOLD_OK=0
      break
    fi
    sleep 5
  done
  if [[ "$HOLD_OK" == "1" ]]; then
    ok "health held for ${SOAK_SECS}s"
  fi
else
  note "skip soak hold (relay down)"
fi

echo "==> 5. Manual checklist reminder (see docs/WAN_SOAK.md)"
note "Browser: connect 9-digit device + password → status 'Relay · FS' when X25519 works"
note "Leave session >5 min; confirm no decrypt errors; flip display if multi-mon"
note "Blip network / wait reconnect (5 tries)"
note "If TURN REST TTL is 1h, leave session >55 min or lower TURN_CREDENTIAL_TTL_SECS=120 for a short test"

echo ""
echo "relay-health-smoke summary: ${PASS} pass, ${FAIL} fail"
if (( FAIL > 0 )); then
  exit 1
fi
echo "relay-health-smoke OK (not a streaming or WAN acceptance result)"
