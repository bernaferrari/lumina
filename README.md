# LuminaFlex

[![CI](https://github.com/bernaferrari/luminaflex/actions/workflows/ci.yml/badge.svg)](https://github.com/bernaferrari/luminaflex/actions/workflows/ci.yml)
[![Rust 1.96](https://img.shields.io/badge/Rust-1.96-000000?logo=rust)](rust-toolchain.toml)
[![Kotlin Multiplatform](https://img.shields.io/badge/Kotlin-Multiplatform-7F52FF?logo=kotlin&logoColor=white)](https://kotlinlang.org/docs/multiplatform.html)
[![Status: Beta](https://img.shields.io/badge/status-beta-F4B400)](#project-status)

**A fast, secure remote desktop for native, mobile, and web clients.**

LuminaFlex combines a Kotlin Multiplatform + Compose application layer with a
Rust media and networking core. It supports direct QUIC sessions, relay-backed
WebRTC, VNC, RDP, browser viewing, screen sharing, file transfer, clipboard
sync, audio, and multiple displays behind one connection model.

> [!IMPORTANT]
> LuminaFlex is an engineering beta. The implementations are available in
> source, but signed desktop installers, app-store releases, and a hosted public
> relay are not published yet. See [Distribution](docs/DISTRIBUTION.md).

## Why LuminaFlex

| | |
|---|---|
| **Native media pipeline** | AV1-first capture, encoding, transport, decoding, and rendering, with hardware paths where the platform supports them. |
| **Private by design** | Authenticated key exchange, per-stream encryption, protected credential storage, and a relay that does not receive session plaintext. |
| **Connection flexibility** | Local discovery, direct QUIC, relay/WebRTC, Tailscale, WireGuard, VNC, RDP, and Media over QUIC. |
| **Shared product surface** | Compose-based desktop, Android, and iOS clients backed by common session, settings, persistence, and policy code. |

The project targets excellent latency and resource use, but does not claim to
outperform another product without controlled device measurements. The
[quality scorecard](docs/QUALITY_SCORECARD.md) documents the evidence required
for those claims.

## What is included

- Remote viewing and control with adaptive bitrate and frame rate
- Screen sharing with local discovery and 9-digit relay device IDs
- Clipboard synchronization, file transfer, audio, multi-display, and session recording
- Desktop VNC and RDP connections
- Android viewer and MediaProjection host
- iOS viewer
- Browser/PWA viewer using WebCodecs, plus Chrome extension source
- Self-hosted signaling relay, device registry, and TURN bootstrap
- Sandboxed, permission-gated session plugins
- Enterprise foundations including OIDC/SSO policy, TOTP, support codes, and session handoff

## Platform support

This table describes implementations present in the repository, not published
consumer releases.

| Platform | Host | Viewer | Primary capture / encode path | Client |
|---|:---:|:---:|---|---|
| **macOS** | ✓ | ✓ | ScreenCaptureKit · VideoToolbox AV1 | Compose Desktop |
| **Windows** | ✓ | ✓ | DXGI · Media Foundation H.264 | Compose Desktop |
| **Linux** | ✓ | ✓ | X11/scrap · rav1e or SVT-AV1 | Compose Desktop |
| **Android** | ✓ | ✓ | MediaProjection · MediaCodec AV1 | Native, minSdk 26 |
| **iOS** | — | ✓ | VideoToolbox / dav1d decode | Native, iOS 14+ |
| **Web** | — | ✓ | WebCodecs AV1 decode | Browser / PWA |

VNC and RDP viewers run on the Compose/JVM desktop targets. For the complete
codec and transport matrix, see [Architecture](ARCHITECTURE.md#6-platform-matrix).

## Quick start

### Requirements

- JDK 17
- Rust 1.96, installed automatically through `rust-toolchain.toml`
- The checked-in Gradle wrapper; no system Gradle installation is needed
- Android SDK + NDK for Android builds
- Xcode for Apple targets
- Docker for the self-hosted relay

On Linux, install the native capture and codec development packages listed in
[Contributing](CONTRIBUTING.md#development-environment).

### Run the desktop app

```bash
git clone https://github.com/bernaferrari/luminaflex.git
cd luminaflex

./scripts/build-rust.sh
./gradlew :app:desktop:run
```

The first command builds the Rust core and generates the UniFFI Kotlin
bindings. On systems without `cargo-ndk`, it skips Android native libraries.

### Common workflows

| Goal | Command |
|---|---|
| Run the desktop client | `make desktop` |
| Build the Android debug app | `make android` |
| Start the local relay | `make relay` |
| Run the browser viewer | `./scripts/demo-web.sh` |
| Build platform installers | `make package-desktop` |
| Build Android and iOS native libraries | `./scripts/build-rust-mobile.sh` |
| Run the complete local test gate | `make test` |
| Reclaim Rust build disk (keeps release artifacts) | `make rust-prune` |

The development relay listens on HTTP `:8080` and QUIC `:4433` by default.
Production self-hosting requires HTTPS, TURN configuration, and operator-owned
secrets; follow [Distribution](docs/DISTRIBUTION.md#self-host-relay-operators).

## Architecture

```mermaid
flowchart LR
    Apps["Desktop · Android · iOS · Web"] --> UI["Compose UI and Orbit ViewModels"]
    UI --> Domain["Domain · persistence · policy"]
    UI --> Engine["Protocol engine"]
    Engine --> FFI["UniFFI bridge"]
    FFI --> Rust["Rust capture · codecs · crypto · transport"]
    Engine --> Backends["QUIC · WebRTC · VNC · RDP · MoQ"]
    Rust <--> Relay["Self-hosted relay"]
```

The repository is organized into three main layers:

- `app/` contains the desktop, Android, iOS, web, and event-log entry points.
- `shared/` contains the KMP domain, engine, connectivity, plugins, and Compose UI.
- `rust/` contains the native capture, codec, crypto, transport, relay, and FFI crates.

Read [ARCHITECTURE.md](ARCHITECTURE.md) for the module map, session flow,
security protocol, codec pipeline, and platform-specific implementations.

## Security model

Native LuminaFlex sessions use authenticated ephemeral X25519 key exchange,
HKDF-SHA256 key derivation, and independent ChaCha20-Poly1305 keys for control,
video, and audio streams. Credentials are sealed at rest using platform-backed
key custody where available.

Browser paths have different forward-secrecy properties depending on whether
they use the native local gateway, WebRTC data-channel key exchange, or the
password-derived fallback. Review [Security](docs/SECURITY.md) before deploying
the web viewer or a public relay.

To report a vulnerability, use GitHub's private
[security advisory form](https://github.com/bernaferrari/luminaflex/security/advisories/new).
Do not open a public issue.

## Quality and performance

```bash
make test       # formatting, dependency policy, Rust/Kotlin/web tests
make quality-9  # engineering gate plus runtime and evidence checks
```

CI additionally compiles the Windows Media Foundation path, macOS hardware
capture/encoding, iOS source sets, Android host tests, the relay, and the web
viewer. Physical-device and competitor claims require explicit evidence; a
successful compile is not treated as proof of product quality.

Useful references:

- [Quality scorecard](docs/QUALITY_SCORECARD.md)
- [Latency bakeoff methodology](docs/LATENCY_BAKEOFF.md)
- [WAN soak testing](docs/WAN_SOAK.md)
- [MoQ smoke testing](docs/MOQ_SMOKE.md)

## Project status

LuminaFlex is under active development. The core product, native clients,
self-hosted relay, browser viewer, and major remote-session capabilities exist
in source. The remaining release work is primarily distribution, signing,
notarization, hosted infrastructure, real-device validation, and store delivery.

## Contributing

Start with [CONTRIBUTING.md](CONTRIBUTING.md). It contains exact setup commands,
the full test matrix, UniFFI regeneration instructions, code-style rules, and
the pull-request checklist.

For major changes, read [ARCHITECTURE.md](ARCHITECTURE.md) and the relevant
security documentation before editing protocol, crypto, credential, or relay
code.

## License

Licensed, at your option, under the [Apache License 2.0](LICENSE-APACHE) or the
[MIT License](LICENSE-MIT). Contributions are accepted under the same terms.
