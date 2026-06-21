#!/usr/bin/env bash
# Record CRD row 7 after a manual MOQ LAN smoke (does not run the viewer).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DOC="$ROOT/docs/CRD_SMOKE.md"
DATE="${SMOKE_DATE:-$(date -u +%Y-%m-%d)}"
ENV="${SMOKE_ENV:-local LAN}"
RESULT="${SMOKE_RESULT:-Pass}"
NOTES="${SMOKE_NOTES:-./scripts/moq-smoke.sh + viewer MOQ}"

python3 <<PY
from pathlib import Path
import re
p = Path("$DOC")
text = p.read_text()
row = f"| 7 | **MOQ (LAN):** relay on 4443, \`./scripts/moq-smoke.sh\`, viewer transport MOQ | $DATE | $ENV | $RESULT | $NOTES |"
if re.search(r"^\| 7 \|", text, re.M):
    text = re.sub(r"^\| 7 \|.*$", row, text, count=1, flags=re.M)
else:
    raise SystemExit("CRD_SMOKE row 7 not found")
p.write_text(text)
print(f"Updated CRD_SMOKE row 7: {RESULT} ({DATE})")
PY