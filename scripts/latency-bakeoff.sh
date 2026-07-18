#!/usr/bin/env bash
# Measure LuminaFlex loopback QUIC + E2EE handshake latency.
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
OUT_MD="${OUT_MD:-docs/LATENCY_BAKEOFF.md}"
EXTERNAL_CMD="${EXTERNAL_CMD:-}"
EXTERNAL_NAME="${EXTERNAL_NAME:-external}"

echo "==> Build rtt_probe (release)"
cargo build --release -p lumina-transport --example rtt_probe --manifest-path rust/Cargo.toml
PROBE_BIN="rust/target/release/examples/rtt_probe"

echo "==> Probe QUIC + E2EE handshake × ${SAMPLES} (in-process loopback)"
PROBE_OUT="$(mktemp)"
"$PROBE_BIN" "$SAMPLES" | tee "$PROBE_OUT"

SUMMARY="$(grep '^SUMMARY' "$PROBE_OUT" | tail -1)"
HS_P50="$(echo "$SUMMARY" | sed -n 's/.*handshake_p50=\([0-9.]*\).*/\1/p')"
HS_P95="$(echo "$SUMMARY" | sed -n 's/.*handshake_p95=\([0-9.]*\).*/\1/p')"
RTT_P50="$(echo "$SUMMARY" | sed -n 's/.*rtt_p50=\([0-9.]*\).*/\1/p')"
RTT_P95="$(echo "$SUMMARY" | sed -n 's/.*rtt_p95=\([0-9.]*\).*/\1/p')"

EXT_NOTE="not measured (set EXTERNAL_CMD to a command that prints latency ms)"
if [[ -n "$EXTERNAL_CMD" ]]; then
  echo "==> External competitor probe: $EXTERNAL_CMD"
  EXT_MS="$(bash -c "$EXTERNAL_CMD" | tail -1 | tr -dc '0-9.')"
  EXT_NOTE="${EXTERNAL_NAME}: ${EXT_MS} ms (operator-supplied)"
fi

HOST_UNAME="$(uname -srm)"
DATE_UTC="$(date -u +%Y-%m-%dT%H:%M:%SZ)"

mkdir -p "$(dirname "$OUT_MD")"
cat > "$OUT_MD" <<EOF
# Latency bakeoff

Automated loopback numbers from \`./scripts/latency-bakeoff.sh\`.

| Field | Value |
|-------|-------|
| **When (UTC)** | ${DATE_UTC} |
| **Host** | ${HOST_UNAME} |
| **Path** | In-process QUIC loopback + X25519 E2EE handshake |
| **Samples** | ${SAMPLES} |

## LuminaFlex (this run)

| Metric | p50 (ms) | p95 (ms) |
|--------|----------|----------|
| Connect + E2EE handshake | ${HS_P50:-?} | ${HS_P95:-?} |
| QUIC transport RTT (\`rtt_ms\`) | ${RTT_P50:-?} | ${RTT_P95:-?} |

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
EXTERNAL_NAME=CRD EXTERNAL_CMD='echo 22' ./scripts/latency-bakeoff.sh
\`\`\`

## Method

1. For each sample, bind an ephemeral \`QuicServer\`, connect a \`QuicClient\` with
   the pinned cert, run \`client_handshake\` / \`server_handshake\`.
2. Record wall-clock handshake time and \`connection.rtt_ms()\`.
3. Write percentile summary to this file.

## Interpreting results

- **RTT p50 ≪ 5 ms on loopback** is expected; WAN is path-dominated.
- **Handshake p50** is session-setup cost, not steady-state glass-to-glass.
- For a fair CRD/RustDesk comparison, run both tools on the **same two machines**
  on LAN and record their in-app latency if exposed.

## Raw probe output

\`\`\`
$(cat "$PROBE_OUT")
\`\`\`
EOF

echo "==> Wrote ${OUT_MD}"
echo "$SUMMARY"
echo "latency-bakeoff OK"
