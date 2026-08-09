#!/usr/bin/env bash
# Repeated fresh QUIC + E2EE sessions with simultaneous encrypted video and
# bidirectional control traffic. Fails on timeout, corruption, ordering errors,
# or a first-frame/full-flow p95 above the configured budgets.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

CYCLES="${CYCLES:-30}"
MESSAGES_PER_DIRECTION="${MESSAGES_PER_DIRECTION:-20}"
export OUT_JSON="${OUT_JSON:-build/quality/reconnect.json}"
export FIRST_FRAME_P95_BUDGET_MS="${FIRST_FRAME_P95_BUDGET_MS:-150}"
export RECONNECT_P95_BUDGET_MS="${RECONNECT_P95_BUDGET_MS:-350}"

echo "==> Authenticated reconnect soak: ${CYCLES} cycles, ${MESSAGES_PER_DIRECTION} messages/direction"
cargo run --release --manifest-path rust/Cargo.toml -p lumina-transport \
  --example reconnect_soak -- "$CYCLES" "$MESSAGES_PER_DIRECTION"
echo "reconnect-soak OK — ${OUT_JSON}"
