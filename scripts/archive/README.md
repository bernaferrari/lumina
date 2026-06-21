# Archived one-off patch scripts

These Python scripts were used during CRD parity and session refactors. They are **not** part of the normal build; keep them for reference or replaying historical diffs.

| Script | Purpose |
|--------|---------|
| `patch-relay-crd-parity.py` | Relay API / CRD alignment |
| `patch-kotlin-crd-parity.py` | Kotlin UI/domain CRD copy |
| `patch-home-vm-crd.py` | Home screen / ViewModel CRD |
| `patch-session-autoreconnect.py` | Auto-reconnect settings wiring |

Run from repo root only if you understand the target tree state: `python3 scripts/archive/<name>.py`.