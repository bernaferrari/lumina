#!/usr/bin/env bash
# Start MoQT relay on 4443 (Docker). For native dev: cargo install moq-relay-ietf && moq-relay-ietf --listen https://127.0.0.1:4443/
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
MOQ_PORT="${MOQ_PORT:-4443}"
echo "==> Building moq-relay image (first run may take several minutes)"
docker compose -f deploy/compose.yml --profile moq build moq-relay
echo "==> Starting moq-relay on https://127.0.0.1:${MOQ_PORT}/"
docker compose -f deploy/compose.yml --profile moq up -d moq-relay
echo "Container started. Verify QUIC media and input with a local viewer."
