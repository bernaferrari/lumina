#!/usr/bin/env bash
# Production relay onboarding: validate TLS certs, start compose stack, print client URLs.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

ENV_FILE="${ENV_FILE:-infra/relay/prod.env}"
COMPOSE=(docker compose -f docker-compose.prod.yml --env-file "$ENV_FILE")

if [[ ! -f "$ENV_FILE" ]]; then
  echo "Missing ${ENV_FILE} — copy infra/relay/prod.env.example and configure."
  exit 1
fi

set -a
# shellcheck disable=SC1090
source "$ENV_FILE"
set +a

DOMAIN="${DOMAIN:-relay.example.com}"
RELAY_PUBLIC_SCHEME="${RELAY_PUBLIC_SCHEME:-https}"
RELAY_PUBLIC_PORT="${RELAY_PUBLIC_PORT:-443}"
TURN_SECRET="${TURN_SECRET:-}"
RELAY_STATE_KEY="${RELAY_STATE_KEY:-}"
EXTERNAL_IP="${EXTERNAL_IP:-}"
TURN_USERNAME="${TURN_USERNAME:-lumina}"
RELAY_TLS_CERT="${RELAY_TLS_CERT:-/certs/relay.crt}"
RELAY_TLS_KEY="${RELAY_TLS_KEY:-/certs/relay.key}"

if [[ -z "$TURN_SECRET" || "$TURN_SECRET" == REPLACE_WITH_STRONG_SECRET ]]; then
  echo "Set TURN_SECRET in ${ENV_FILE} before deploying."
  exit 1
fi

if [[ -z "$RELAY_STATE_KEY" || "$RELAY_STATE_KEY" == REPLACE_WITH_BASE64_32_BYTE_KEY ]]; then
  echo "Set RELAY_STATE_KEY to a base64-encoded 32-byte key in ${ENV_FILE}."
  echo "Generate one with: openssl rand -base64 32"
  exit 1
fi

if [[ -z "$EXTERNAL_IP" || "$EXTERNAL_IP" == REPLACE_WITH_PUBLIC_IPV4 ]]; then
  echo "Set EXTERNAL_IP in ${ENV_FILE} before deploying."
  exit 1
fi

echo "==> Validate TLS certificate files"
RELAY_TLS_CERT_HOST="${RELAY_TLS_CERT_HOST:-}"
RELAY_TLS_KEY_HOST="${RELAY_TLS_KEY_HOST:-}"

if [[ -z "$RELAY_TLS_CERT_HOST" || -z "$RELAY_TLS_KEY_HOST" ]]; then
  if [[ -f infra/certs/relay.crt && -f infra/certs/relay.key ]]; then
    RELAY_TLS_CERT_HOST="infra/certs/relay.crt"
    RELAY_TLS_KEY_HOST="infra/certs/relay.key"
  else
    echo "    No RELAY_TLS_CERT_HOST/KEY — generating dev certs"
    ./scripts/generate-dev-certs.sh
    RELAY_TLS_CERT_HOST="infra/certs/relay.crt"
    RELAY_TLS_KEY_HOST="infra/certs/relay.key"
    RELAY_PUBLIC_PORT="${RELAY_PUBLIC_PORT:-8443}"
  fi
fi

for cert_path in "$RELAY_TLS_CERT_HOST" "$RELAY_TLS_KEY_HOST"; do
  if [[ ! -f "$cert_path" ]]; then
    echo "ERROR: TLS file not found: ${cert_path}"
    exit 1
  fi
done

export ROOT RELAY_TLS_CERT_HOST RELAY_TLS_KEY_HOST RELAY_PUBLIC_PORT

echo "==> Render coturn production config"
mkdir -p infra/coturn
export TURN_SECRET EXTERNAL_IP DOMAIN
python3 - <<'PY'
import os
import pathlib

root = pathlib.Path(os.environ["ROOT"])
template = (root / "infra/coturn/turnserver.prod.conf.example").read_text()
out = template.replace("REPLACE_WITH_STRONG_SECRET", os.environ["TURN_SECRET"])
out = out.replace("REPLACE_WITH_PUBLIC_IPV4", os.environ["EXTERNAL_IP"])
out = out.replace("lumina.example.com", os.environ["DOMAIN"])
path = root / "infra/coturn/turnserver.prod.conf"
path.write_text(out)
# Contains the TURN secret — keep it readable by owner only.
os.chmod(path, 0o600)
print(f"Wrote {path}")
PY

echo "==> Start production relay stack"
"${COMPOSE[@]}" up -d --build

RELAY_URL="${RELAY_PUBLIC_SCHEME}://${DOMAIN}:${RELAY_PUBLIC_PORT}"
if [[ "$RELAY_PUBLIC_SCHEME" == "https" && "$RELAY_PUBLIC_PORT" == "443" ]]; then
  RELAY_URL="${RELAY_PUBLIC_SCHEME}://${DOMAIN}"
elif [[ "$RELAY_PUBLIC_SCHEME" == "http" && "$RELAY_PUBLIC_PORT" == "80" ]]; then
  RELAY_URL="${RELAY_PUBLIC_SCHEME}://${DOMAIN}"
fi

echo ""
echo "Relay production stack is up."
echo "  Relay URL:   ${RELAY_URL}"
echo "  Web viewer:  ${RELAY_URL}/"
echo "  STUN:        stun:${DOMAIN}:3478"
echo "  TURN:        turn:${DOMAIN}:3478 (udp/tcp)"
echo "  TURNS:       turns:${DOMAIN}:5349 (tls)"
echo ""
echo "lumina-relay TLS: RELAY_TLS_CERT=${RELAY_TLS_CERT} RELAY_TLS_KEY=${RELAY_TLS_KEY}"
echo "(host mounts: ${RELAY_TLS_CERT_HOST} -> ${RELAY_TLS_CERT})"
echo ""
echo "Register a host:"
echo "  RELAY_URL=${RELAY_URL} ./scripts/onboard-host.sh"
