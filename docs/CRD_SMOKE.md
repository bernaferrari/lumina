# CRD manual smoke checklist

Run before claiming **P0 green**. Record results below — do **not** mark parity done without filled evidence rows.

**Automated (API):** `make smoke` or `./scripts/crd-smoke-automated.sh` — web tests, relay health, bootstrap, device flow, magic-link stub, unit tests. Relay: `LUMINA_RELAY_URL` (default `http://127.0.0.1:8080`). Start relay: `make relay` or `docker compose -f deploy/compose.yml up -d lumina-relay`.

**Gateway native FS (local web):** `./scripts/gateway-fs-smoke.sh` — private device pairing, pinned host authentication and negotiated video codec/profile. Full UI: `./scripts/demo-web.sh`. This is a trusted local bridge that decrypts native media for the browser.

**Auxiliary scripts:** WAN TURN — `./scripts/wan-turn-smoke.sh` or `./scripts/verify-turn.sh` (bootstrap iceServers must include STUN+TURN) · WAN soak — `./scripts/wan-soak.sh` (health + TURN REST + gateway FS + hold) · Latency bakeoff — `./scripts/latency-bakeoff.sh` → [LATENCY_BAKEOFF.md](LATENCY_BAKEOFF.md).
Steps from [`docs/design/crd-parity.md`](design/crd-parity.md#manual-acceptance-smoke). Relay URL: Settings, `config/default.yaml`, or `LUMINA_DEFAULT_RELAY_URL` ([`DISTRIBUTION.md`](DISTRIBUTION.md)).

| # | Scenario | Date | Environment | Pass/Fail | Notes |
|---|----------|------|-------------|-----------|-------|
| A | **Automated API** (`make smoke`) | 2026-06-21 | local | Skip | relay unreachable; unit tests only |
| 1 | **Web:** viewer → private owner invitation; trusted application origin separate from relay | | | not yet executed | |
| 2 | **Desktop:** Home → device card or quick start → session | | | not yet executed | |
| 3 | **Relay:** owner invitation authenticates endpoint; routing code/password alone is rejected | | | not yet executed | |
| 4 | **Continue:** Last device card reconnects | | | not yet executed | |
| 5 | **Transport:** Settings → WebRTC; relay 9-digit session (LTE → home NAT) | | | not yet executed | |
| 6 | **Auto-reconnect:** Blip Wi‑Fi during session (setting on; up to 5 tries) | | | not yet executed | |
| 7 | **MOQ (LAN):** relay on 4443, `./scripts/moq-smoke.sh`, viewer transport MOQ | | | not yet executed | |
| 8 | **Gateway FS:** `./scripts/gateway-fs-smoke.sh` or `./scripts/demo-web.sh` | | | not yet executed | |

**Row 7 template (experimental MoQ):** relay `docker compose -f deploy/compose.yml --profile moq up -d --build moq-relay`, host `WITH_RELAY=0 ./scripts/moq-smoke.sh`, viewer Settings→Network→MoQ (developer mode only), LAN IP:4433. Pass = video + pointer/keyboard.

**Environment template:** relay URL, TURN on/off, host OS, viewer OS, network path.

**Related:** `docs/design/crd-parity.md` · `./scripts/verify-turn.sh` (operators)
