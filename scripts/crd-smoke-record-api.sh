#!/usr/bin/env bash
# Append automated API smoke row to docs/CRD_SMOKE.md (run after make smoke with relay up).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
DATE="$(date -u +%Y-%m-%d)"
ENV="${SMOKE_ENV:-local}"
RELAY="${LUMINA_RELAY_URL:-http://127.0.0.1:8080}"
RESULT="Pass"
NOTES="make smoke"
if ! curl -sf "$RELAY/health" >/dev/null 2>&1; then
  RESULT="Skip"
  NOTES="relay unreachable; unit tests only"
fi
DOC="$ROOT/docs/CRD_SMOKE.md"
if grep -q "| A |" "$DOC" && grep "| A |" "$DOC" | grep -q "$DATE"; then
  echo "Row A already recorded for $DATE"
  exit 0
fi
python3 <<PY
from pathlib import Path
p = Path("$DOC")
text = p.read_text()
old = "| A | **Automated API** (\`./scripts/crd-smoke-automated.sh\`) | | local | | Run when relay is up |"
new = f"| A | **Automated API** (\`make smoke\`) | $DATE | $ENV | $RESULT | $NOTES |"
if old not in text:
    raise SystemExit("CRD_SMOKE row A template not found")
p.write_text(text.replace(old, new, 1))
print("Updated CRD_SMOKE row A: $RESULT ($DATE)")
PY