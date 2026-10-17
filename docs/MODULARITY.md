# Lumina modularity guide

This document describes the intended layering after the maintainability pass. Prefer adding code at the lowest layer that does not need UI/Orbit.

## Kotlin Multiplatform (`shared/`)

```
:shared:ui          Compose screens + Orbit ViewModels (orchestration only)
    ↓
:shared:connectivity  Connect/relay/discovery use cases
:shared:domain        Config, models, security, repos
:shared:engine        Protocol engines + Rust FFI bridge
:shared:plugins       Session plugins
```

Boundary seams:

- `:host-agent` is a dependency of `:app:desktop` only; `shared/ui` consumes it through the `DesktopHostLauncher` interface, installed by the desktop entry point at startup.
- `shared:connectivity` business logic (discovery scans, onboarding journeys) is engine-free; only its `Rust*` FFI adapters and `SunshineAddComputerFailureClassifier` may import `com.lumina.engine`.

### Session surface (`:shared:ui` `viewmodel/` and `viewmodel/session/`)

`SessionViewModel` and `SessionEngineObserver` live in `viewmodel/`; the
controllers they delegate to live in `viewmodel/session/`.

| Type | Responsibility |
|------|----------------|
| `SessionViewModel` | Orbit intents, connection lifecycle, UI state |
| `SessionConnectCoordinator` | Profile resolve, negotiate, reconnect policy |
| `SessionMediaServices` | Audio playback/capture, recording, collaboration sends |
| `SessionInputActions` | Keyboard/mouse/text dispatch to `ProtocolEngine` |
| `SessionInputMath` | Pure viewport/pointer math (unit-tested) |
| `SessionRemoteIo` | Finder listing, file transfer, clipboard send |
| `SessionEngineObserver` | Frame/metrics/clipboard/file event pumps |

### Home surface (`viewmodel/` and `viewmodel/home/`)

`HomeViewModel` lives in `viewmodel/`; its coordinators live in `viewmodel/home/`.

| Type | Responsibility |
|------|----------------|
| `HomeViewModel` | Discovery, connect navigation, settings UI state |
| `HomeSettingsCoordinator` | ConfigRepository writes for settings toggles |
| `HomeConnectCoordinator` | Relay/VNC/RDP/address connect prep, validation, onboarding hints |

### Screen helpers

- `SessionScreenHelpers.kt` — status labels, connecting copy, canvas→frame mapping (no Compose state)

## Web viewer (`app/web/src/`)

| Module | Responsibility |
|--------|----------------|
| `app.js` | Bootstrap, connect lifecycle, chrome/input binding |
| `session-state.js` | Default transport/session UI state factories |
| `session-audio.js` | Mic capture + audio toolbar |
| `session-control.js` | Control-plane send helpers |
| `session-collab.js` | Collaborator cursors |
| `session-files.js` | File transfer |
| `session-displays.js` | Display picker |
| `protocol.js` / `crypto.js` / `relay.js` / `webrtc.js` | Wire formats & transports |

## Rust performance core (`rust/`)

Crates are split by concern (`lumina-capture`, `encode`, `transport`, `vnc`, `rdp`, `moq`, `relay`, `ffi`, …).

### `lumina-ffi` (UniFFI surface)

`lib.rs` is a thin module index + re-exports. Implementation lives in:

| Module | Responsibility |
|--------|----------------|
| `errors.rs` / `types.rs` | FFI errors + records/callbacks |
| `engine.rs` | Shared engine state |
| `session_api.rs` | init/connect/disconnect/displays |
| `control_api.rs` | input/clipboard/collab/audio |
| `file_api.rs` | remote FS + transfers |
| `pumps.rs` | frame/metrics/control receive loops |
| `webrtc_transport.rs` / `vpx_decode.rs` / `presentation.rs` | feature-gated paths (`webrtc`, `mobile-vpx-decode`/`software-decode`) |
| `host.rs`, `vnc.rs`, `rdp.rs`, `moq_transport.rs`, … | protocol backends |

### `lumina-relay`

| Module | Responsibility |
|--------|----------------|
| `main.rs` | Process entry; wires the `lumina_relay` library crate (`lib.rs`) |
| `server.rs` | Listener hardening: connection caps, timeouts, TLS bind |
| `rate_limit.rs` | Per-network rate-limit buckets (IPv6 /64, IPv4-mapped as IPv4) |
| `state.rs` | `AppState`, ephemeral maps, request DTOs |
| `auth.rs` | scrypt password hashing, device IDs, TOTP |
| `util.rs` | ICE/TURN, client IP and trusted proxies, token compare, session helpers |
| `store.rs` | SQLite device/session/support-code/history ledger |
| `sso.rs` / `sso_store.rs` | OIDC RP + group ACL bindings |
| `routes.rs` | Router wiring + CORS + shared helpers |
| `routes/device_routes.rs` | Register/connect/heartbeat/queue/pin |
| `routes/session_routes.rs` | History, notes, transfer handoff |
| `routes/security_routes.rs` | Support codes, 2FA, magic-link stub |
| `routes/webrtc_routes.rs` | SDP/ICE signaling |
| `routes/sso_routes.rs` | authorize/callback/verify |
| `routes/api_routes.rs` | Bearer automation API |
| `routes/health_routes.rs` | health + bootstrap |

## Adding features (checklist)

1. **Pure logic / policy** → `domain` or a `*Math` / `*Policy` object with unit tests.
2. **Engine I/O** → `engine` / `connectivity` / session `*Services` / `*Io` (suspend, no Orbit).
3. **UI state** → ViewModel intent that calls (1)/(2) and `reduce`/`postSideEffect`.
4. **Compose layout only** → screen/component file; extract helpers if the file exceeds ~400 lines of non-UI logic.
5. **Cross-platform FFI** → add/adjust `lumina-ffi` module; keep `#[uniffi::export]` names stable; Kotlin bridges call through `RustEngineBridge`.

## Quality gates

`./scripts/ship.sh` runs web unit tests, the Rust build, fmt/clippy/cargo-deny/tests, ktlint, and Kotlin desktop/Android tests plus an Android debug assemble. `make test` runs the same checks without the Rust build and Android assemble.

## Characterization tests (session / home connect)

| Test | Locks |
|------|--------|
| `SessionLifecyclePolicyTest` | auto-reconnect policy, FFI error humanization, recording toasts, input math |
| `SessionInputMathTest` | pointer normalization / trackpad drag |
| `HomeConnectValidationTest` | relay URL / support code / device ID / address validation + onboarding hints |
| `SessionTransportPolicyTest` | LAN vs relay transport coercion |
