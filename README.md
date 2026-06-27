# LuminaFlex

High-performance, cross-platform remote desktop built with **Kotlin Multiplatform + Compose** (UI/orchestration) and **Rust** (capture, encode, transport, crypto).

## Architecture

```
Compose UI (:shared:ui, :app:*)
    ↓
Domain Layer (:shared:domain) — ViewModels, capability negotiation, config
    ↓
Protocol Engine (:shared:engine) — abstract + Rust FFI (UniFFI)
    ↓
Connectivity (:shared:connectivity) — QUIC P2P, relay, mDNS, Tailscale
    ↓
Rust Core (rust/*) — capture, AV1 encode, quinn transport, E2EE
```

## Modules

| Module | Description |
|--------|-------------|
| `:app:android` | Android client (primary target) |
| `:app:desktop` | Windows/macOS/Linux Compose Desktop |
| `:app:ios` | iOS Compose Multiplatform entry |
| `app/web` | Browser viewer (WebCodecs AV1 + WebSocket gateway) |
| `:shared:domain` | Models, use cases, SQLDelight persistence |
| `:shared:engine` | Protocol abstraction + Rust bridge |
| `:shared:connectivity` | P2P, relay, discovery |
| `:shared:plugins` | Sandboxed plugin system |
| `:shared:ui` | Compose screens, theme, navigation |
| `:host-agent` | Kotlin launcher for Rust headless agent |
| `rust/lumina-*` | Rust performance core crates |

## Repository setup

Quality gate before every push: `./scripts/ship.sh`

### Relay

Production and compose stacks use the **Rust** `lumina-relay` binary (`rust/lumina-relay`, image via `relay/Dockerfile`).
The historical Python server lives under `scripts/archive/relay/` for API reference only.

## Quick Start

### Prerequisites

- JDK 17+
- **Gradle 9.5.1** (wrapper) + **AGP 9.2.1**
- Rust 1.87+ (`rustup`) — the core uses 1.87-stable APIs (`is_multiple_of`, `div_ceil`)
- Android SDK (for Android builds; **minSdk 26 / Android 8.0 Oreo**)
- Xcode (for iOS builds, macOS only)

### Build Rust core

```bash
chmod +x scripts/build-rust.sh scripts/clean-artifacts.sh
./scripts/build-rust.sh
```

After `./scripts/clean-artifacts.sh`, rebuild before running demos. On macOS, optional HW paths:

```bash
cargo build --release -p lumina-host-agent --manifest-path rust/Cargo.toml \
  --features lumina-capture/sck,lumina-encode/videotoolbox
```

### Run desktop client

```bash
./gradlew :app:desktop:run
```

### M2 LAN demo (QUIC + AV1, Rust CLI)

```bash
chmod +x scripts/demo-m2.sh
./scripts/demo-m2.sh
```

### M3 desktop demo (Compose canvas + clipboard/file/display)

```bash
chmod +x scripts/demo-m3.sh
./scripts/demo-m3.sh
# or: make demo-m3
```

Starts the host agent, then launches the Compose Desktop client. Decoded RGBA frames render on `SessionScreen`; toolbar supports display cycling, clipboard sync, and file upload.

### M4 demo (Android host + desktop viewer, collab/plugins)

```bash
chmod +x scripts/demo-m4.sh
./scripts/demo-m4.sh
# or: make demo-m4
```

Builds mobile Rust FFI and the Android APK, syncs the host TLS cert, and launches the desktop viewer. On Android, tap **Share This Device** to start screen-capture hosting (AV1 via MediaCodec). Enable **Live status notification** (default on) for a promoted ongoing Android live-update style alert with viewer status, fps, and a **Stop sharing** action. With `adb reverse tcp:4433 tcp:4433`, the desktop client connects to `127.0.0.1:4433`. Session toolbar adds collaboration cursors and bidirectional audio negotiation; builtin plugins (metrics overlay, collaboration) load automatically.

Manual terminals (M2 CLI viewer):

```bash
cargo run -p lumina-host-agent --manifest-path rust/Cargo.toml -- \
  --bind 127.0.0.1:4433 --fps 30 --cert-out config/host-cert.der

cargo run -p lumina-viewer --manifest-path rust/Cargo.toml -- \
  --host 127.0.0.1:4433 --cert config/host-cert.der
```

### Web viewer (Chrome / Edge)

Browsers cannot speak QUIC directly, so a small **web gateway** bridges WebSocket ↔ QUIC:

```bash
chmod +x scripts/demo-web.sh
./scripts/demo-web.sh
```

Then open **http://127.0.0.1:8080**, enter your computer (`127.0.0.1`), and click **Connect**.

#### One-click install (like Chrome Remote Desktop)

**Chrome extension** — toolbar icon → Connect:

```bash
python3 scripts/generate-web-icons.py   # once
```

Chrome → Extensions → Developer mode → **Load unpacked** → select `app/web/extension`.  
Full steps: [app/web/install.html](app/web/install.html) (also served at `/install.html` when the relay is running).

**PWA** — open the viewer in Chrome and click **Install app** (or ⋮ → Install LuminaFlex) for a home-screen shortcut with the same flow.

| Piece | Role |
|-------|------|
| `app/web` | Polished web UI — AV1 via WebCodecs, smooth scaling, paste/type, watch-only |
| `app/web/extension` | Chrome MV3 extension — one-click open + auto-connect |
| `lumina-web-gateway` | Rust bridge: one WS client ↔ QUIC viewer session to the host |
| `lumina-relay` | Rust relay: device registry + WebRTC signaling; serves the static web app + PWA manifest on `:8080` |

Best experience: Chrome or Edge on desktop/laptop with hardware AV1 decode. **LAN** uses the web gateway (`demo-web.sh`). **Relay** (9-digit device ID) uses WebRTC in the browser (`demo-relay.sh`) with E2EE when the host registers its certificate.

### Relay demo (WebRTC + 9-digit device ID)

```bash
chmod +x scripts/demo-relay.sh
./scripts/demo-relay.sh
```

Opens the web viewer with a registered device ID and password. The host shares one capture pipeline for QUIC and relay WebRTC.

### Self-host relay (Docker)

```bash
docker compose up --build
```

Relay API: `http://localhost:8080` · QUIC: `localhost:4433`

#### Relay HTTP API

All endpoints are JSON over HTTP. `GET`/auth endpoints take credentials as
query params (`?deviceId=&token=` for a device bearer token, or
`?sessionId=&token=` for a session token). `POST` bodies are JSON.

| Method | Path | Auth | Description |
|--------|------|------|-------------|
| `POST` | `/v1/devices/register` | — | Register a device; returns `deviceId` + one-time `password` + bearer `token`. |
| `POST` | `/v1/devices/heartbeat` | device token | Keep a device marked online (refreshes `lastSeen`). |
| `POST` | `/v1/devices/connect` | password | Open a relay session for a device; returns `sessionId` + `token` + ICE. |
| `GET`  | `/v1/devices` | token | List the caller's own + pinned devices. |
| `GET`  | `/v1/devices/pending` | device token | Poll for a pending inbound session. |
| `POST` | `/v1/devices/support-code` | device token | Mint a one-time support code. |
| `POST` | `/v1/devices/support-connect` | code | Redeem a support code into a session. |
| `GET`  | `/v1/sessions/{id}` | — | Fetch a session token by id. |
| `GET`  | `/v1/sessions/history` | token | Recent session-connect log (hashed viewer IP, transport, duration). |
| `POST` | `/v1/webrtc/signal` | session token | Exchange WebRTC SDP / ICE for a session. |

##### Automation REST API (AnyDesk parity)

These endpoints expose the relay for programmatic control. All are auth-gated
(a valid device bearer token or session token).

| Method | Path | Body / Query | Description |
|--------|------|-------------|-------------|
| `GET`  | `/v1/api/devices` | `?deviceId=&token=` | List **all** registered devices with live `online` status. |
| `POST` | `/v1/api/sessions/create` | `{"deviceId","token",?"transport"}` | Open a session using the device bearer token (no password); returns `sessionId` + `token`. |
| `GET`  | `/v1/api/sessions/{id}/status` | `?deviceId=&token=` | Session status: `active`/`ended`, transport, `startedAt`, `durationSec`. |

Example (create + check a session):

```bash
curl -sX POST http://localhost:8080/v1/api/sessions/create \
  -H 'content-type: application/json' \
  -d '{"deviceId":"123456789","token":"<bearer-token>"}'
curl -s "http://localhost:8080/v1/api/sessions/<sessionId>/status?deviceId=123456789&token=<bearer-token>"
```

## Performance targets

LuminaFlex is tuned to beat **Chrome Remote Desktop**, **Screens**, and **macOS Screen Sharing** on LAN latency and visual quality. Current stack:

| Stage | Today | Next (to match/beat native) |
|-------|-------|-----------------------------------------------------|
| Capture | **ScreenCaptureKit** (macOS) / **DXGI** (Win) / scrap (Linux, BGRA zero-copy) | zero-copy GPU surface capture (Metal/DXGI), DMA-BUF (Linux) |
| Encode | **VideoToolbox** (macOS) / **MediaCodec** (Android) / rav1e (software fallback) @ 12 Mbps, 60 fps | 10-bit HDR, perceptual ROI bitrate ladders |
| Transport | QUIC + latest-frame-wins queues | **BBR** congestion control, optional **FEC** |
| Decode | **MediaCodec** (Android) / dav1d (desktop, software) | **GPU texture presentation** (Metal / Surface) |

**Already applied:** 60 fps defaults, 1080p downscale cap on large displays, frame-diff skip on static UIs, pipelined host capture/encode/send, non-blocking Android host QUIC send, `OnImageAvailableListener` capture (no polling), 12 Mbps AV1 bitrate.

Run the host with performance flags:

```bash
cargo run --release -p lumina-host-agent --manifest-path rust/Cargo.toml -- \
  --bind 127.0.0.1:4433 --fps 60 --bitrate-kbps 12000 --max-width 1920 --max-height 1080
```

## Connectivity (LAN, Tailscale, relay)

LuminaFlex resolves host endpoints in priority order: **registry** (scan results) → **pinned hosts** → **Tailscale peers** → **WireGuard** → **direct hostname** → **relay fallback**.

| Path | How it works |
|------|----------------|
| **LAN / mDNS** | `_lumina._tcp` discovery on desktop (JmDNS) and Android (NsdManager) |
| **Tailscale** | Desktop uses `tailscale status --json`; mobile detects `100.x` CGNAT addresses |
| **Pinned** | `connectivity.preconnectHosts` in `config/default.yaml` |
| **Relay** | HTTP signaling at `connectivity.relayUrl`, QUIC tunnel via Rust relay |

### Tailscale WAN demo

On the **host** (macOS/Linux with Tailscale):

```bash
# Bind on all interfaces so Tailscale peers can reach the agent
cargo run --release -p lumina-host-agent --manifest-path rust/Cargo.toml -- \
  --bind 0.0.0.0:4433 --fps 60 --bitrate-kbps 12000

tailscale ip -4   # note the 100.x address
```

On the **viewer** (Compose desktop or Android):

1. Tap **Enable Tailscale** on the home screen (or set `connectivity.tailscaleEnabled: true`).
2. Tap **Scan** — online tailnet peers appear with a **Tailscale** badge.
3. Connect to the peer by hostname (e.g. `my-macbook`) or pin it in config:

```yaml
connectivity:
  tailscaleEnabled: true
  preconnectHosts:
    - "my-macbook@100.64.0.2:4433"
```

### Manual / LAN connect

```yaml
viewer:
  hostAddress: "192.168.1.50:4433"
connectivity:
  preconnectHosts:
    - "office-desktop@192.168.1.50:4433"
```

Connect to host id `office-desktop` or use a literal address like `100.64.0.2:4433`.

## Configuration

Runtime config lives in `config/default.yaml`. All settings are overridable via UI toggles and support hot-swapping transports/codecs.

## Development Roadmap

- [x] **M1 scaffold** — module structure, protocol abstraction, UniFFI bridge, Compose UI
- [x] **M2 speed core** — scrap capture, rav1e AV1, quinn QUIC, dav1d decode, LAN demo
- [x] **M3 parity** — QUIC control channel, clipboard/file transfer, multi-display, Compose RGBA canvas, UniFFI desktop bridge
- [x] **M4 features** — bidirectional A/V (control-channel + negotiation), collab cursors, builtin plugins, Android host (MediaProjection + AV1)
- [x] **M5 web viewer (beta)** — `app/web` + `lumina-web-gateway` (WebSocket bridge; Compose Wasm later)
- [x] **M5 relay web** — browser WebRTC viewer, relay E2EE cert, `demo-relay.sh`
- [ ] **M5 release** — AI assist (plugin stub), printing (plugin stub), full Compose Wasm parity

## License

MIT OR Apache-2.0 (Rust). Open-core model planned for cloud relay + pro plugins.