#!/usr/bin/env bash
# Automated CRD API smoke (local relay). UI rows in docs/CRD_SMOKE.md still manual.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

RELAY="${LUMINA_RELAY_URL:-http://127.0.0.1:8080}"
DATE="$(date -u +%Y-%m-%d)"

pass() { echo "PASS: $1"; }
fail() { echo "FAIL: $1"; exit 1; }

echo "==> Web unit tests"
node app/web/test/protocol.test.mjs
node app/web/test/crypto.test.mjs
node app/web/test/relay.test.mjs
pass "web unit tests"

RELAY_SKIP=1
if curl -sf "$RELAY/health" >/dev/null 2>&1; then
  RELAY_SKIP=0
  pass "relay health"
else
  echo "SKIP: relay not reachable at $RELAY (docker compose -f deploy/compose.yml up -d lumina-relay)"
fi

if [[ "$RELAY_SKIP" == "0" ]]; then
  echo "==> Bootstrap"
  curl -sf "$RELAY/v1/bootstrap" >/dev/null
  pass "GET /v1/bootstrap"

  # Device enrollment is closed by default: pass the relay's RELAY_REGISTRATION_TOKEN.
  REGISTRATION_AUTH=()
  if [[ -n "${RELAY_REGISTRATION_TOKEN:-}" ]]; then
    REGISTRATION_AUTH=(-H "Authorization: Bearer ${RELAY_REGISTRATION_TOKEN}")
  fi
  echo "==> Device register + connect + pending transport"
  REG=$(curl -sf -X POST "$RELAY/v1/devices/register" ${REGISTRATION_AUTH[@]+"${REGISTRATION_AUTH[@]}"} -H 'content-type: application/json' -d '{"name":"smoke","platform":"macos"}')
  DEVICE_ID=$(echo "$REG" | python3 -c "import sys,json; print(json.load(sys.stdin)['deviceId'])")
  PASSWORD=$(echo "$REG" | python3 -c "import sys,json; print(json.load(sys.stdin)['password'])")
  TOKEN=$(echo "$REG" | python3 -c "import sys,json; print(json.load(sys.stdin)['token'])")
  curl -sf -X POST "$RELAY/v1/devices/heartbeat" -H 'content-type: application/json' -d "{\"deviceId\":\"$DEVICE_ID\",\"token\":\"$TOKEN\"}" >/dev/null
  CONN=$(curl -sf -X POST "$RELAY/v1/devices/connect" -H 'content-type: application/json' -d "{\"deviceId\":\"$DEVICE_ID\",\"password\":\"$PASSWORD\",\"transport\":\"WEBRTC\"}")
  echo "$CONN" | python3 -c "import sys,json; j=json.load(sys.stdin); assert j.get('agreedTransport')=='WEBRTC', j.get('agreedTransport')"
  PENDING=$(curl -sf "$RELAY/v1/devices/pending?deviceId=$DEVICE_ID" \
    -H "Authorization: Bearer $TOKEN")
  echo "$PENDING" | python3 -c "import sys,json; j=json.load(sys.stdin); assert j.get('agreedTransport')=='WEBRTC', j.get('agreedTransport')"
  CONN_MOQ=$(curl -sf -X POST "$RELAY/v1/devices/connect" -H 'content-type: application/json' -d "{\"deviceId\":\"$DEVICE_ID\",\"password\":\"$PASSWORD\",\"transport\":\"MOQ\"}")
  echo "$CONN_MOQ" | python3 -c "import sys,json; j=json.load(sys.stdin); assert j.get('agreedTransport')=='MOQ', j.get('agreedTransport')"
  pass "relay agreedTransport MOQ"

  pass "relay device flow + agreedTransport"

  echo "==> Magic link stub"
  CODE=$(curl -s -o /dev/null -w '%{http_code}' -X POST "$RELAY/v1/auth/magic-link/request" -H 'content-type: application/json' -d '{"email":"smoke@test.com"}')
  test "$CODE" = "202" || fail "magic-link status $CODE"
  pass "magic-link stub 202"
fi

echo "==> Rust + Kotlin gates"
cargo test -p lumina-relay -q --manifest-path rust/Cargo.toml
./gradlew :shared:domain:desktopTest :shared:connectivity:desktopTest :app:desktop:compileKotlinDesktop --quiet

echo ""

if [[ -x "$ROOT/scripts/crd-smoke-record-api.sh" ]]; then
  "$ROOT/scripts/crd-smoke-record-api.sh" || true
fi
echo "Automated smoke OK ($DATE). Relay API: $([[ $RELAY_SKIP == 0 ]] && echo full || echo skipped)."
