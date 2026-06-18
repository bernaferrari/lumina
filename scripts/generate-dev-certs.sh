#!/usr/bin/env bash
# Self-signed TLS material for local relay + coturn (development only).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${ROOT}/infra/certs"
mkdir -p "$OUT"

if [[ -f "${OUT}/relay.crt" && -f "${OUT}/relay.key" ]]; then
  echo "Certs already exist in ${OUT}"
  exit 0
fi

openssl req -x509 -newkey rsa:4096 -sha256 -days 825 -nodes \
  -keyout "${OUT}/relay.key" \
  -out "${OUT}/relay.crt" \
  -subj "/CN=lumina.local/O=LuminaFlex Dev" \
  -addext "subjectAltName=DNS:localhost,DNS:lumina.local,IP:127.0.0.1"

chmod 600 "${OUT}/relay.key"
echo "Wrote ${OUT}/relay.crt and relay.key"