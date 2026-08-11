# Epic `remote-88f` closeout

Decisions against the current tree (2026-07-18). Prefer closing or finishing residual
work over migrations that do not improve production behavior.

## Children

| Bead | Verdict | Evidence |
|------|---------|----------|
| **88f.1** UniFFI credential AEAD | **Closed earlier** | `secret_seal`/`secret_open` + `SecretCipherBackendBinder`; see [UNIFFI_CREDENTIAL_AEAD.md](UNIFFI_CREDENTIAL_AEAD.md) |
| **88f.2** webrtc-rs → str0m | **Close — not needed now** | Production host/browser WAN path uses **webrtc-rs** (`default = ["webrtc"]`). `str0m-webrtc` already exists as an **optional** feature with incomplete ICE (host candidates only; no TURN gather). Full cutover is multi-day risk for no measured reliability win after TURN REST + ICE timeout/loopback fixes. Re-open only if webrtc-rs blocks a concrete bug. |
| **88f.3** Durable relay store | **Close — done + residual fix** | SQLite `RelayStore` already owns devices, sessions, support codes, history, transfers. Ephemeral maps (signals, rate limits, queues) correctly stay in-memory. **Gap fixed:** open sessions are rehydrated into the auth cache on process start + lazy SQLite fallback in `validate_session_token`. |
| **88f.4** GPU presentation | **Close — active optimized Skia path** | Compose/skiko does not expose the renderer's Metal context, so an IOSurface cannot be safely adopted into the same context. The permanently unavailable bridge facade was removed. Desktop presentation now explicitly uses the tested path: VideoToolbox BGRA is sampled without a BGRA→RGBA permutation and each renderer reuses its instance-owned Skia bitmap backing store. Runtime frame/latency evidence remains the gate for replacing it with a native surface. |

## Parent epic

Close `remote-88f` when all children are closed. Original description also mentioned host onboarding, TURN, web relay parity — delivered outside this epic via WAN/TURN REST/packaging/FS E2EE work on `nmb`.

## Do not do

- Force-enable `str0m-webrtc` as default without TURN candidate gather.
- Postgres/Dolt for single-node self-host relay (SQLite WAL is the right default).
- Half-finished Metal JNI without Compose context sharing plan.
