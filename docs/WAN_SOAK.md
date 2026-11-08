# Relay health and sustained session acceptance

The automated health smoke checks relay HTTP health, TURN credential bootstrap
and the gateway smoke path. It does not keep a media session open and cannot
prove WAN streaming, TURN renewal, or reconnect. Complete the live session
checks separately.

## Automated

```bash
# Local stack. Enrollment is closed unless the relay has a registration token;
# the soak and smoke scripts send the same RELAY_REGISTRATION_TOKEN as a bearer token.
export RELAY_REGISTRATION_TOKEN="$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')"
docker compose -f deploy/compose.yml up -d coturn lumina-relay

# Health + TURN REST + gateway FS + short hold
./scripts/relay-health-smoke.sh

# Longer hold
SOAK_SECS=600 ./scripts/relay-health-smoke.sh

# Against a deployed relay
RELAY_URL=https://relay.example.com RUN_GATEWAY_FS=0 ./scripts/relay-health-smoke.sh
```

| Step | Command / check | Pass criteria |
|------|-----------------|---------------|
| Health | `GET $RELAY_URL/health` | `{"ok":true}` |
| TURN REST | `./scripts/wan-turn-smoke.sh` | `turnCredentialMode=rest`, STUN+TURN in `iceServers` |
| Gateway FS | `./scripts/gateway-fs-smoke.sh` | `e2ee_mode=gateway-native-fs` |
| Hold | soak loop | health stays up for `SOAK_SECS` |

## Real native session on Linux or macOS

Run a moving 1080p60 fixture on the Omarchy host and verify its actual executable
hash as described in [native CPU acceptance](native-cpu-engine.md#long-duration-cpu-acceptance).
Build matching native viewer bindings first. Keep the host certificate and
credential in a private directory, outside the repository. Then run:

```bash
LUMINA_ACCEPTANCE_HOST=host:4434 \
LUMINA_ACCEPTANCE_IDENTITY_DIR=/private/verified-identity \
./scripts/native-session-soak.sh
```

The default duration is eight hours. Set `LUMINA_ACCEPTANCE_SOAK_SECONDS=60` for
a setup smoke, which is not an eight-hour result. The script uses the real
Kotlin/UniFFI viewer, checks continuing frames and metadata, frame gaps, warmed
RSS and thread growth, and writes JSONL plus JUnit output under `build/quality/`.
It rejects skipped tests. It sends no remote input. A reachable LAN or off-site
QUIC endpoint works without a public relay or internet access; label the actual
route in your evidence. The Linux viewer samples process threads with `ps nlwp`.

This harness does not prove forced WebRTC/TURN relay delivery, input-to-photon,
audio or transfer recovery. Those remain mandatory physical/browser acceptance
items below. `wan-soak.sh` remains a compatibility alias for the health smoke.

## Manual (browser WAN)

1. Register host with relay (app **Share this computer** or `./scripts/onboard-host.sh`).
2. Open web viewer at the relay origin (or packaged web root).
3. Connect with **9-digit ID + device password**.
4. Status / path chip:
   - **`Relay · FS`** / `webrtc-native-fs` → browser X25519 over data channel (goal).
   - **`Relay`** + password E2EE → fallback (still encrypted; no FS).
5. Exercise:
   - [ ] Video decrypts (no “waiting for session keys” stuck)
   - [ ] Input moves cursor
   - [ ] Multi-monitor switch (if available) recovers with keyframe
   - [ ] Toggle watch-only on/off; fine-grained permissions restore
   - [ ] Kill Wi‑Fi 10s → auto-reconnect ≤5 tries
   - [ ] Leave idle past host `--idle-timeout-minutes` if set → disconnect
6. TURN REST long session (optional):
   - Set `TURN_CREDENTIAL_TTL_SECS=120` on relay for a short test.
   - Confirm viewer schedules ICE refresh (console: no freeze at expiry).

## Prod deploy

```bash
cp deploy/relay/prod.env.example deploy/relay/prod.env
# DOMAIN, TURN_SECRET, EXTERNAL_IP, TLS paths
./scripts/onboard-relay-prod.sh
RELAY_URL=https://$DOMAIN ./scripts/relay-health-smoke.sh
```

## Record

Append a row to [CRD_SMOKE.md](CRD_SMOKE.md) or note date/RELAY_URL/result in the PR.
