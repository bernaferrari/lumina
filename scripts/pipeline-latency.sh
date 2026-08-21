#!/usr/bin/env bash
# Measure in-process capture/encode/decode/present stage times.
#
# This is NOT glass-to-glass and is NOT a competitor bakeoff.
# Transport RTT (if included) is the existing loopback QUIC probe.
#
# Usage:
#   ./scripts/pipeline-latency.sh
#   SAMPLES=30 ./scripts/pipeline-latency.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

SAMPLES="${SAMPLES:-20}"
OUT_JSON="${OUT_JSON:-build/quality/pipeline-latency.json}"
INCLUDE_RTT="${INCLUDE_RTT:-1}"

echo "==> Build pipeline_probe (release)"
cargo build --release -p lumina-ffi --example pipeline_probe --manifest-path rust/Cargo.toml

PROBE_BIN="rust/target/release/examples/pipeline_probe"
echo "==> Probe encode/decode stages × ${SAMPLES} (in-process loopback)"
PROBE_JSON="$("$PROBE_BIN" "$SAMPLES")"

RTT_JSON="null"
if [[ "$INCLUDE_RTT" == "1" ]]; then
  echo "==> Probe QUIC transport RTT (in-process loopback; not glass-to-glass)"
  cargo build --release -p lumina-transport --example rtt_probe --manifest-path rust/Cargo.toml
  RTT_OUT="$(rust/target/release/examples/rtt_probe "$SAMPLES" | grep '^SUMMARY' | tail -1 || true)"
  RTT_P50="$(echo "$RTT_OUT" | sed -n 's/.*rtt_p50=\([0-9.]*\).*/\1/p')"
  RTT_P95="$(echo "$RTT_OUT" | sed -n 's/.*rtt_p95=\([0-9.]*\).*/\1/p')"
  RTT_P99="$(echo "$RTT_OUT" | sed -n 's/.*rtt_p99=\([0-9.]*\).*/\1/p')"
  if [[ -n "${RTT_P50:-}" ]]; then
    RTT_JSON=$(printf '{"p50_ms": %s, "p95_ms": %s, "p99_ms": %s}' "$RTT_P50" "$RTT_P95" "$RTT_P99")
  fi
fi

mkdir -p "$(dirname "$OUT_JSON")"
python3 - "$OUT_JSON" "$PROBE_JSON" "$RTT_JSON" <<'PY'
import json, sys
out, probe_raw, rtt_raw = sys.argv[1], sys.argv[2], sys.argv[3]
probe = json.loads(probe_raw)
probe["transport_rtt_ms"] = None if rtt_raw == "null" else json.loads(rtt_raw)
probe["not_glass_to_glass"] = True
probe["not_competitor_bakeoff"] = True
probe["claim"] = "loopback-pipeline-stages"
if "notes" not in probe:
    probe["notes"] = (
        "In-process stage times only. Transport RTT is QUIC loopback smoothed RTT. "
        "These numbers are not glass-to-glass and must not be compared to AnyDesk or RustDesk."
    )
with open(out, "w", encoding="utf-8") as handle:
    json.dump(probe, handle, indent=2)
    handle.write("\n")
print(f"==> Wrote {out}")
PY

echo "$PROBE_JSON" | python3 -c 'import json,sys; d=json.load(sys.stdin); print("pipeline-latency OK (not glass-to-glass)")'
