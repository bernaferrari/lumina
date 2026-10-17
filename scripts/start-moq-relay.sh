#!/usr/bin/env bash
# Start MoQT relay on 4443 (Docker). For native dev: cargo install moq-relay-ietf && moq-relay-ietf --listen https://0.0.0.0:4443/
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
MOQ_PORT="${MOQ_PORT:-4443}"
echo "==> Building moq-relay image (first run may take several minutes)"
docker compose -f deploy/compose.yml --profile moq build moq-relay
echo "==> Starting moq-relay on https://127.0.0.1:${MOQ_PORT}/"
docker compose -f deploy/compose.yml --profile moq up -d moq-relay
echo "==> Waiting for relay (TLS handshake may take a moment)"
for _ in $(seq 1 30); do
  if curl -skf "https://127.0.0.1:${MOQ_PORT}/" >/dev/null 2>&1; then
    echo "MoQT relay is up."
    exit 0
  fi
  sleep 1
done
echo "WARN: health probe inconclusive — relay container may still be starting. Check: docker compose -f deploy/compose.yml --profile moq logs moq-relay"
exit 0