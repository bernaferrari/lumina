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
- `:shared:domain` provides cross-module primitives including `LuminaLog` (`logging/LuminaLog.kt`, structured multiplatform logging that strips throwable messages/stack traces by default so credentials cannot leak) and `suspendRunCatching` (`coroutines/SuspendRunCatching.kt`, coroutine-safe `runCatching` that always rethrows `CancellationException`).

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

`app/web/tsconfig.json` enables strict TypeScript static checking over JSDoc-annotated ES modules (`allowJs: true`, `checkJs: true`, `strict: true`, `noEmit: true`), verified in CI via `tsc`.

| Module | Responsibility |
|--------|----------------|
| `app.js` | Thin bootstrap wiring DOM, chrome, input, shortcuts, health, and session controllers |
| `viewer-dom.js` | Typed DOM element queries, view helpers, dialogs, and theme state |
| `viewer-chrome.js` | Connection form, recent hosts/relay devices lists, toolbar controls, SSO chip, and PWA install prompt |
| `viewer-session.js` | Session lifecycle orchestrator delegating to `viewer-transport.js` (relay/WebRTC/wormhole), `viewer-gateway.js` (gateway WS), `viewer-video.js` (decryption, codec selection, latest-slot decode), `viewer-events.js` (wire event routing), and `viewer-types.d.ts` |
| `viewer-input.js` | Pointer, touch, wheel, focus, and keyboard input forwarding |
| `viewer-shortcuts.js` | Global keyboard shortcuts, PNG screenshot export, and clipboard paste |
| `viewer-health.js` | Connection health dashboard (RTT/FPS/bitrate, signal bars, 30s RTT sparkline) |
| `host.js` | Browser-share (`WebHost`) orchestrator delegating to `host-video.js` (WebCodecs encoding & framing), `host-relay.js` (relay registration, heartbeats, room cleanup), and `host-signaling.js` (WebRTC SDP/ICE signaling & pre-auth handshake inbox) |
| `session-state.js` | Default transport/session UI state factories |
| `session-audio.js` | Mic capture + audio toolbar |
| `session-control.js` | Control-plane send helpers |
| `session-collab.js` | Collaborator cursors |
| `session-files.js` | File transfer |
| `session-displays.js` | Display picker |
| `protocol.js` / `crypto.js` / `ml-kem-768.js` / `native-handshake.js` / `relay.js` / `webrtc.js` | Wire formats, FIPS 203 ML-KEM-768 + X25519 hybrid handshake, & transports |

## Rust performance core (`rust/`)

Crates are split by concern (`lumina-capture`, `encode`, `transport`, `vnc`, `rdp`, `gliff`, `moq`, `relay`, `ffi`, …). Larger internal subsystems are organized as focused submodule directories rather than monolithic files:

- `lumina-core/src/control/` — `constants.rs`, `message.rs`, `parsers.rs`, `payloads.rs`, `session_open.rs`, `json.rs`, `file_status.rs`, `folder_status.rs`
- `lumina-core/src/file_browser/` — `types.rs`, `listing.rs`, `policy.rs`, `download.rs`
- `lumina-core/src/folder_transfer/` — `manifest.rs`, `plan.rs`, `receipt.rs`, `fs_ops.rs`, `export.rs`
- `lumina-transport/src/webrtc/` — `config.rs`, `connect.rs`, `peer.rs`, `signaling.rs`
- `lumina-host-agent/src/control/` — `session_loop.rs`, `handlers.rs`, `power_vpn.rs`, `companion.rs`, `admission.rs`
- `lumina-host-agent/src/companion_dispatch/` — `desktop_mode.rs`, `hyprland.rs`, `input.rs`, `menu.rs`, `shortcuts.rs`, `virtual_display.rs`, `windows.rs`
- `lumina-rdp/src/rdpdr_backend/` — `create.rs`, `io.rs`, `metadata.rs`, `path.rs`, `query.rs`
- `lumina-vnc/src/client/` — `framebuffer.rs`, `messages.rs`, `io.rs`
- `lumina-ffi/src/received_file/` — `store.rs`, `publish.rs`

### `lumina-ffi` (UniFFI surface)

`lib.rs` is a thin module index + re-exports. Viewer operations are bound to explicit `NativeViewerSession` handles (`session_api/viewer_session.rs`) rather than legacy free-function `ENGINE` globals. On Kotlin, `RustEngineBridge` implements focused capability interfaces declared in `:shared:engine` (`NativeBridgeInterfaces.kt`: `NativeViewerTransport`, `NativeWebRtcBridge`, `NativeHostBridge`, `NativeFileBridge`, `NativeTunnelBridge`, `NativeSecretCipher`). On iOS, `shared/engine/lumina-ffi-ios/Sources/` splits the Objective-C/Swift bridge into `LuminaFfiBridge.swift`, `LuminaFfiDelegates.swift`, `LuminaFfiBridge+{Viewer,Files,Host,Vnc,VncSftp,Rdp,RdpShare}.swift`, `LuminaReceivedFiles.swift`, `LuminaVideoDecoder.swift`, and `LuminaGpuVideoView.swift`. Implementation lives in:

| Module | Responsibility |
|--------|----------------|
| `errors.rs` / `types.rs` | FFI errors + records/callbacks |
| `engine/` (`state.rs`, `registry.rs`, `control_dispatch.rs`) | Internal session registry backing `NativeViewerSession` leases |
| `session_api.rs` (`connect.rs`, `viewer_session.rs`) | `NativeViewerSession` handles, QUIC connect/disconnect, display enumeration |
| `control_api.rs` | input/clipboard/collab/audio |
| `file_api.rs` | remote FS + transfers |
| `pumps/` (`encoded.rs`, `frame.rs`, `control.rs`) | frame/encoded-packet/metrics/control receive loops |
| `webrtc_transport.rs` / `vpx_decode.rs` / `presentation.rs` | feature-gated paths (`webrtc`, `mobile-vpx-decode`/`software-decode`) |
| `host.rs` (`input_queue.rs`, `control_loop.rs`, `listener.rs`, `grants.rs`), `vnc.rs`, `rdp.rs`, `gliff.rs`, `moq_transport.rs`, … | protocol backends |

### `lumina-relay`

| Module | Responsibility |
|--------|----------------|
| `main.rs` | Process entry; wires the `lumina_relay` library crate (`lib.rs`) |
| `server.rs` | Listener hardening: connection caps, timeouts, TLS bind |
| `rate_limit.rs` | Per-network rate-limit buckets (IPv6 /64, IPv4-mapped as IPv4) |
| `state.rs` | `AppState`, ephemeral maps, request DTOs |
| `auth.rs` | scrypt password hashing, device IDs, TOTP |
| `util/` (`network.rs`, `tokens.rs`, `ice.rs`, `session.rs`, `eviction.rs`) | Client IP and trusted proxies, constant-time token comparison, ICE/TURN credentials, session reservation, and eviction helpers |
| `store.rs` | SQLite device/session/support-code/history ledger |
| `sso.rs` / `sso_store.rs` | OIDC RP + group ACL bindings |
| `routes.rs` | Router wiring + CORS + shared helpers |
| `routes/device_routes.rs` | Register/connect/heartbeat/queue/pin |
| `routes/session_routes.rs` | History, notes, transfer handoff |
| `routes/security_routes.rs` | Support codes and 2FA setup/disable |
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
