#!/usr/bin/env bash
# Measure Lumina loopback QUIC + E2EE handshake latency.
#
# Usage:
#   ./scripts/latency-bakeoff.sh
#   SAMPLES=30 ./scripts/latency-bakeoff.sh
#   EXTERNAL_NAME=RustDesk EXTERNAL_CMD='echo 18.5' ./scripts/latency-bakeoff.sh
#
# Writes docs/LATENCY_BAKEOFF.md
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

SAMPLES="${SAMPLES:-20}"
OUT_MD="${OUT_MD-docs/LATENCY_BAKEOFF.md}"
OUT_JSON="${OUT_JSON:-build/quality/latency.json}"
EXTERNAL_CMD="${EXTERNAL_CMD:-}"
EXTERNAL_NAME="${EXTERNAL_NAME:-external}"
HANDSHAKE_P95_BUDGET_MS="${HANDSHAKE_P95_BUDGET_MS:-75}"
RTT_P95_BUDGET_MS="${RTT_P95_BUDGET_MS:-10}"

echo "==> Build rtt_probe (release)"
cargo build --release -p lumina-transport --example rtt_probe --manifest-path rust/Cargo.toml
PROBE_BIN="rust/target/release/examples/rtt_probe"

echo "==> Probe QUIC + E2EE handshake × ${SAMPLES} (in-process loopback)"
PROBE_OUT="$(mktemp)"
trap 'rm -f "$PROBE_OUT"' EXIT
"$PROBE_BIN" "$SAMPLES" | tee "$PROBE_OUT"

SUMMARY="$(grep '^SUMMARY' "$PROBE_OUT" | tail -1)"
HS_P50="$(echo "$SUMMARY" | sed -n 's/.*handshake_p50=\([0-9.]*\).*/\1/p')"
HS_P95="$(echo "$SUMMARY" | sed -n 's/.*handshake_p95=\([0-9.]*\).*/\1/p')"
HS_P99="$(echo "$SUMMARY" | sed -n 's/.*handshake_p99=\([0-9.]*\).*/\1/p')"
RTT_P50="$(echo "$SUMMARY" | sed -n 's/.*rtt_p50=\([0-9.]*\).*/\1/p')"
RTT_P95="$(echo "$SUMMARY" | sed -n 's/.*rtt_p95=\([0-9.]*\).*/\1/p')"
RTT_P99="$(echo "$SUMMARY" | sed -n 's/.*rtt_p99=\([0-9.]*\).*/\1/p')"

if [[ -z "$HS_P95" || -z "$RTT_P95" ]]; then
  echo "latency-bakeoff: probe did not emit parseable percentiles" >&2
  exit 1
fi

EXT_NOTE="not measured (set EXTERNAL_CMD to a command that prints latency ms)"
if [[ -n "$EXTERNAL_CMD" ]]; then
  echo "==> External competitor probe: $EXTERNAL_CMD"
  EXT_MS="$(bash -c "$EXTERNAL_CMD" | tail -1 | tr -dc '0-9.')"
  EXT_NOTE="${EXTERNAL_NAME}: ${EXT_MS} ms (operator-supplied)"
fi

HOST_UNAME="$(uname -srm)"
DATE_UTC="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

if [[ -n "$OUT_MD" ]]; then
  mkdir -p "$(dirname "$OUT_MD")"
fi
mkdir -p "$(dirname "$OUT_JSON")"
cat > "$OUT_JSON" <<EOF
{
  "schema": 1,
  "samples": ${SAMPLES},
  "handshake_ms": {"p50": ${HS_P50}, "p95": ${HS_P95}, "p99": ${HS_P99}},
  "rtt_ms": {"p50": ${RTT_P50}, "p95": ${RTT_P95}, "p99": ${RTT_P99}},
  "budgets_ms": {"handshake_p95": ${HANDSHAKE_P95_BUDGET_MS}, "rtt_p95": ${RTT_P95_BUDGET_MS}}
}
EOF
if [[ -n "$OUT_MD" ]]; then
cat > "$OUT_MD" <<EOF
# Latency bakeoff

Automated loopback numbers from \`./scripts/latency-bakeoff.sh\`.

| Field | Value |
|-------|-------|
| **When (UTC)** | ${DATE_UTC} |
| **Host** | ${HOST_UNAME} |
| **Path** | In-process QUIC loopback + hybrid X25519 and ML-KEM-768 handshake |
| **Samples** | ${SAMPLES} |

## Lumina (this run)

| Metric | p50 (ms) | p95 (ms) | p99 (ms) | Budget p95 (ms) |
|--------|----------|----------|----------|-----------------|
| Connect + E2EE handshake | ${HS_P50:-?} | ${HS_P95:-?} | ${HS_P99:-?} | ${HANDSHAKE_P95_BUDGET_MS} |
| QUIC transport RTT (\`rtt_ms\`) | ${RTT_P50:-?} | ${RTT_P95:-?} | ${RTT_P99:-?} | ${RTT_P95_BUDGET_MS} |

> Handshake includes QUIC setup + authenticated X25519 ECDHE (one-time session
> cost). Transport RTT is quinn's smoothed RTT after the handshake — the floor
> for input/video latency before encode/decode/display.

## Competitor

| Tool | Result |
|------|--------|
| ${EXTERNAL_NAME} | ${EXT_NOTE} |

\`\`\`bash
# Same LAN — inject a competitor's reported RTT/latency:
EXTERNAL_NAME=RustDesk EXTERNAL_CMD='echo 18.5' ./scripts/latency-bakeoff.sh
EXTERNAL_NAME=AnyDesk EXTERNAL_CMD='echo 22' ./scripts/latency-bakeoff.sh
\`\`\`

## Method

1. For each sample, bind an ephemeral \`QuicServer\`, connect a \`QuicClient\` with
   the pinned cert, run \`client_handshake\` / \`server_handshake\`.
2. Record wall-clock handshake time and \`connection.rtt_ms()\`.
3. Write percentile summary to this file.

## Interpreting results

- **RTT p50 ≪ 5 ms on loopback** is expected; WAN is path-dominated.
- **Handshake p50** is session-setup cost, not steady-state glass-to-glass.
- For a fair RustDesk/AnyDesk comparison, run every tool on the **same two machines**
  on LAN and record their in-app latency if exposed.

## Raw probe output

\`\`\`
$(cat "$PROBE_OUT")
\`\`\`
EOF
fi

if [[ -n "$OUT_MD" ]]; then
  echo "==> Wrote ${OUT_MD}"
fi
echo "==> Wrote ${OUT_JSON}"
echo "$SUMMARY"
if ! awk -v actual="$HS_P95" -v budget="$HANDSHAKE_P95_BUDGET_MS" 'BEGIN { exit !(actual <= budget) }'; then
  echo "latency-bakeoff: handshake p95 ${HS_P95}ms exceeds ${HANDSHAKE_P95_BUDGET_MS}ms" >&2
  exit 1
fi
if ! awk -v actual="$RTT_P95" -v budget="$RTT_P95_BUDGET_MS" 'BEGIN { exit !(actual <= budget) }'; then
  echo "latency-bakeoff: RTT p95 ${RTT_P95}ms exceeds ${RTT_P95_BUDGET_MS}ms" >&2
  exit 1
fi
echo "latency-bakeoff OK"
