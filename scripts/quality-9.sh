#!/usr/bin/env bash
# Evidence-backed 8.5+/10 engineering gate. Physical-device evidence remains
# a separate release requirement and is never fabricated by this script.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

mkdir -p build/quality

echo "==> Full correctness, security, formatting, and platform compile gate"
make test
TREE_STATE="clean"
if [[ -n "$(git status --porcelain)" ]]; then
  TREE_STATE="dirty"
fi
cat > build/quality/engineering-gates.json <<EOF
{
  "schema": 1,
  "passed": true,
  "commit": "$(git rev-parse HEAD)",
  "tree_state": "$TREE_STATE",
  "captured_at": "$(date -u +%Y-%m-%dT%H:%M:%SZ)"
}
EOF

OUT_MD="" SAMPLES="${SAMPLES:-50}" ./scripts/latency-bakeoff.sh
CYCLES="${CYCLES:-30}" MESSAGES_PER_DIRECTION="${MESSAGES_PER_DIRECTION:-20}" ./scripts/reconnect-soak.sh
./scripts/codec-readiness.sh
./scripts/support-bundle.sh
REQUIRE_DEVICE_EVIDENCE="${REQUIRE_DEVICE_EVIDENCE:-0}" node scripts/quality-scorecard.mjs

echo "quality-9 engineering evidence complete"
echo "Set REQUIRE_DEVICE_EVIDENCE=1 for the final release claim gate."
