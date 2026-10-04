# Architecture

## 1. Overview

Lumina is a high-performance, cross-platform remote desktop built with **Kotlin
Multiplatform + Compose** (UI, orchestration, persistence) on top of a **Rust** core
(capture, encode, transport, E2EE crypto). Its differentiators are a single native AV1
pipeline tuned to beat Chrome Remote Desktop on LAN latency, end-to-end encryption where
even the relay cannot decrypt media, and a multi-transport design (QUIC P2P, relay
WebRTC, VNC/RDP, MoQ) behind one capability-negotiated session.

## 2. Architecture Diagram

```mermaid
flowchart TD
  subgraph Clients["App entry points (Kotlin/Compose + Web)"]
    APP["app:android · desktop · ios"]
    WEB["app/web (WebCodecs browser viewer)"]
    HOST["host-agent (headless launcher)"]
  end
  subgraph Shared["KMP shared modules"]
    UI["ui — Compose screens · Orbit ViewModels"]
    ENG["engine — ProtocolEngine + Rust FFI bridge (UniFFI)"]
    CONN["connectivity — P2P/relay/discovery use cases"]
    DOM["domain — config · models · SQLDelight · credential vault"]
    NET["network — socket helpers"]
    PLG["plugins — sandboxed session plugins"]
  end
  subgraph Rust["Rust workspace (lumina-*)"]
    FFI["lumina-ffi (UniFFI surface)"]
    MEDIA["capture → encode → transport → decode"]
    CRYPTO["lumina-crypto (E2EE)"]
    RELAY["lumina-relay (HTTP signaling · registry)"]
  end

  APP --> UI --> ENG --> FFI --> MEDIA
  UI --> CONN --> RELAY
  UI --> DOM
  ENG --> CRYPTO
  HOST --> FFI
  WEB <--> GW["web-gateway / relay: WebSocket ↔ QUIC/WebRTC"]
  GW --> Rust
```

## 3. Module Map

### Kotlin Multiplatform (`shared/`)

| Module | Responsibility |
|--------|----------------|
| `:shared:domain` | Config (`default.yaml`), models, capability negotiation, SQLDelight persistence, `CredentialVault`, `SecretCipher` |
| `:shared:engine` | `ProtocolEngine` abstraction + `RustEngineBridge` (UniFFI); VNC/RDP/MoQ/relay engines; adaptive quality |
| `:shared:connectivity` | Endpoint resolution (mDNS → pinned → Tailscale → WireGuard → relay), relay auth, session transport policy |
| `:shared:network` | Coroutines-based socket/connection helpers |
| `:shared:plugins` | Sandboxed session plugins (metrics overlay, collaboration) |
| `:shared:ui` | Compose screens, theme, navigation, Orbit ViewModels (`Session*`, `Home*`) |
| `:shared:eventlog` | Shared session-event logging (sources live at `app/eventlog`, wired as `:shared:eventlog` via a `settings.gradle.kts` projectDir override) |

### App entry points

| App | Role |
|-----|------|
| `:app:desktop` | Windows/macOS/Linux Compose Desktop viewer + host wizard |
| `:app:android` | Android viewer + MediaProjection host (primary mobile target) |
| `:app:ios` | iOS Compose viewer |
| `app/web` | Browser/PWA viewer: AV1 via WebCodecs, WebSocket (LAN) or WebRTC (relay) |
| `host-agent/` (root module `:host-agent`) | Kotlin launcher for the headless Rust host agent |

### Rust workspace (`rust/`, 17 crates)

| Crate | Responsibility |
|-------|----------------|
| `lumina-core` | Core types, session management, capability negotiation |
| `lumina-crypto` | E2EE: X25519 ECDHE handshake, HKDF, ChaCha20-Poly1305 channels |
| `lumina-ffi` | UniFFI bindings layer between Kotlin and Rust (thin module index) |
| `lumina-capture` | Cross-platform screen capture (SCK/DXGI/scrap/MediaProjection) |
| `lumina-encode` | Video/audio encoding: AV1 (rav1e/SVT/VideoToolbox/MediaCodec), VP8/9, Opus |
| `lumina-decode` | AV1/VP8/VP9 decode: dav1d (sw), VideoToolbox (hw) |
| `lumina-transport` | QUIC (quinn), WebRTC (webrtc-rs default; optional str0m), latest-frame-wins queues, metrics |
| `lumina-sunshine` | Bounded Sunshine GameStream pairing, RTSP/RTP session, input encryption, and encoded access units |
| `lumina-moq` | Media-over-QUIC subscriber/publisher transport |
| `lumina-discovery` | Cross-platform mDNS/Bonjour (`_lumina._tcp`) host discovery |
| `lumina-vnc` | RFB 3.8 VNC viewer client (TCP + clipboard) |
| `lumina-vnc-gateway` | WebSocket bridge from browsers to VNC/RFB servers |
| `lumina-rdp` | Cross-platform RDP client (IronRDP) |
| `lumina-relay` | Production relay: HTTP signaling + SQLite device registry + TURN bootstrap |
| `lumina-host-agent` | Headless host agent binary (capture → encode → QUIC serve) |
| `lumina-viewer` | Standalone QUIC + AV1 desktop viewer demo |
| `lumina-web-gateway` | WebSocket bridge from browsers to Lumina QUIC hosts |

## 4. Security Model

### E2EE handshake (`lumina-crypto`)

Session keys are established over the control stream by an authenticated ephemeral
**X25519 ECDHE** handshake (length-prefixed JSON frames before normal traffic):

```
viewer                                              host
ClientHello{eph_pub, random}          ─────►
                                      ◄─────        ServerHello{eph_pub, random}
AuthProof{client→proof}               ─────►        (host verifies; aborts on mismatch)
                                      ◄─────        AuthProof{server→proof}  (viewer verifies)
```

Both sides derive session keys with HKDF-SHA256 from the ephemeral shared secret,
endpoint-owned pairing credential and full transcript. Protocol version 2 requires
mutual endpoint proofs before readiness, directional control AEAD, and canonical
video header authentication. Relay routing passwords, support tokens and relay-minted
session secrets are not endpoint authority. A paired relay connection requires
WebRTC and locally confirmed trust; unsupported peers need an update.

The browser viewer uses the same native-compatible proof and authenticated record
protocol. Its JavaScript code origin must be trusted independently of the routing
relay: a malicious page server can read the private invitation fragment. Advanced
settings allow a trusted viewer application to select a separate HTTPS relay.
Browser host invitations rotate and expire on the capture owner.

MoQ's salted credential-derived media path has a separate trust/reordering policy;
it does not provide paired WebRTC's per-device control authority. The local web
gateway decrypts before browser delivery and is a trusted local bridge.
See [Security](docs/SECURITY.md) and the [version 2 wire protocol](docs/PAIRED_RELAY_PROTOCOL.md)
for boundaries, record layout and verification gates.

### Relay role (`lumina-relay`)

- HTTP signaling on `:8080` (axum + rustls TLS); device registry backed by **rusqlite**.
- On register, issues a **9-digit device ID** + one-time password; stores only the
  **scrypt hash** of the password — never plaintext.
- Brokers WebRTC SDP/ICE (`/v1/webrtc/signal`, cursor-based role-tagged ICE trickle),
  serves STUN/TURN bootstrap (`GET /v1/bootstrap` and the auth-gated
  `GET /v1/webrtc/ice` for mid-session credential refresh), rate-limits, and
  serves the static web app + PWA manifest behind standard hardening headers
  (nosniff/DENY/CSP; HSTS when the relay terminates TLS).
- Paired endpoint credentials do not enter routing APIs. A separate trusted web application origin is required to protect browser keys from the page operator.

### Credential storage (`:shared:domain`)

- `CredentialVault` persists per-host VNC/RDP/relay passwords in a SQLDelight
  `host_credential` table, sealed with `SecretCipher`.
- `SecretCipher` prefers the engine's Rust ChaCha20-Poly1305 backend. Its random
  256-bit data key is stored in an owner-only desktop file, wrapped by Android
  Keystore, or stored as a device-only iOS Keychain item. There is no deterministic
  or compatibility key path: invalid and unsealed records are rejected.
- Config credential fields (relay/TURN/viewer tokens) are sealed at the storage boundary;
  config files are chmod **0600** on POSIX. Plaintext credential fields are discarded.

## 5. Codec Pipeline

```
Capture ──► Encode ──► Transport ──► Decode ──► Render
```

| Stage | Implementation |
|-------|----------------|
| **Capture** | ScreenCaptureKit (macOS) · DXGI (Windows) · scrap/X11 BGRA (Linux) · MediaProjection (Android). Frame-diff skip on static UIs; 1080p downscale cap. |
| **Encode** | VideoToolbox AV1 (macOS) · MediaCodec AV1 (Android) · rav1e / SVT-AV1 (software) · Media Foundation H264 (Windows) · VP8/VP9 (`vpx`) · Opus audio. Defaults: 12 Mbps, 60 fps. |
| **Transport** | QUIC (quinn) with latest-frame-wins queues on `:4433`; per-stream AEAD. Relay path: WebRTC (**webrtc-rs** default; optional str0m). Optional MoQ via relay (`:4443`). Web: WebSocket ↔ QUIC gateway. |
| **Decode** | dav1d (desktop, software) · VideoToolbox (macOS hw) · MediaCodec (Android) · WebCodecs AV1 (browser) · vpx. |
| **Render** | Compose RGBA canvas (Kotlin) · WebCodecs canvas (web). `AdaptiveQualityController` drives bitrate/fps from `RustStreamMetrics` (latency, fps, bitrateKbps, packetLoss, jitterMs). |

## 6. Platform Matrix

| Platform | Host | Viewer | Capture | Encode | Decode | Client |
|----------|:----:|:------:|---------|--------|--------|--------|
| **macOS** | ✓ | ✓ | ScreenCaptureKit | VideoToolbox AV1 | VideoToolbox / dav1d | Compose Desktop |
| **Windows** | ✓ | ✓ | DXGI | MF H264 | dav1d | Compose Desktop |
| **Linux** | ✓ | ✓ | scrap/X11 | rav1e / SVT-AV1 | dav1d | Compose Desktop |
| **Android** | ✓ | ✓ | MediaProjection | MediaCodec AV1 | MediaCodec | Native (minSdk 26) |
| **iOS** | — | ✓ | — | — | VideoToolbox / dav1d | Native (iOS 15+, `gradle.properties`) |
| **Web** | — | ✓ | — | — | WebCodecs AV1 | Browser / PWA / Chrome ext |

VNC and RDP backends run wherever a Compose/JVM viewer exists, bridged through
`lumina-vnc` / `lumina-rdp` with an optional Lumina QUIC file channel on `:4433`.

## 7. Build & Test

**Prerequisites:** JDK 17 · Gradle 9.6.1 (wrapper) · AGP 9.2.1 · Rust 1.96+ · Android SDK · Xcode (iOS, macOS only).

```bash
# Rust core (desktop dylib + UniFFI bindings)
./scripts/build-rust.sh                       # make rust
./scripts/build-rust-mobile.sh                # Android JNI + iOS XCFramework + Swift bindings

# macOS hardware encode/capture (optional)
cargo build --release -p lumina-host-agent --manifest-path rust/Cargo.toml \
  --features lumina-capture/sck,lumina-encode/videotoolbox

# Native clients
./gradlew :app:desktop:run                    # Compose Desktop (Win/macOS/Linux)
./gradlew :app:android:assembleDebug          # Android APK
./gradlew :app:desktop:packageDmg :app:desktop:packageMsi :app:desktop:packageDeb   # installers

# Self-host relay (HTTP :8080 · QUIC :4433)
docker compose up --build                     # make relay

# Web viewer (LAN via WebSocket gateway)
./scripts/demo-web.sh                         # open http://127.0.0.1:8080
```

**Tests:**

```bash
make test                                     # full gate
cd rust && cargo test --workspace             # Rust unit/integration tests
./gradlew :shared:domain:build :shared:engine:build :app:desktop:build   # KMP compile + tests
```

Domain characterization tests lock session lifecycle policy, input math, transport
coercion, and connect validation; config/credential tests assert on-disk secrets stay
sealed. LAN/relay end-to-end smoke tests: `scripts/crd-smoke-automated.sh`,
`scripts/demo-relay.sh`.
