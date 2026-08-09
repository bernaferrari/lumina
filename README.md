# LuminaFlex

[![CI](https://github.com/luminaflex/lumina-flex/actions/workflows/ci.yml/badge.svg)](https://github.com/luminaflex/lumina-flex/actions/workflows/ci.yml)
[![License: MIT/Apache-2.0](https://img.shields.io/badge/license-MIT%2FApache--2.0-blue.svg)](#license)
[![Rust 1.96](https://img.shields.io/badge/Rust-1.96-orange.svg)](#quick-start)
[![Kotlin Multiplatform](https://img.shields.io/badge/Kotlin-Multiplatform-7F52FF.svg)](#source--build-support)
[![Status: Beta](https://img.shields.io/badge/status-beta-yellow.svg)](#roadmap)

High-performance, cross-platform remote desktop built with **Kotlin Multiplatform + Compose** (UI/orchestration) on a **Rust** core (capture, AV1 encode, QUIC transport, E2EE crypto). The native pipeline is optimized for low LAN latency; the included benchmark currently measures LuminaFlex's transport floor, not a verified competitor comparison.

## Features

- **AV1-first pipeline** — VideoToolbox / MediaCodec / rav1e encode, dav1d + WebCodecs decode, Opus audio, adaptive bitrate/fps
- **End-to-end encryption** — Native: X25519 ECDHE + HKDF + ChaCha20-Poly1305 (forward secrecy). Web LAN: gateway + `--device-password` runs the same native handshake. Web WAN/relay: X25519 over the WebRTC control data channel when supported; otherwise password-derived video key (no FS) with JS ChaCha fallback
- **Multi-transport sessions** — QUIC P2P (quinn), relay WebRTC (**webrtc-rs** default; optional incomplete `str0m-webrtc`), VNC, RDP, Media-over-QUIC behind one capability-negotiated connection
- **Discovery & connectivity** — mDNS (`_lumina._tcp`), Tailscale, WireGuard, pinned hosts, relay fallback
- **Remote control** — clipboard sync, file transfer, multi-display, bidirectional audio, collaboration cursors
- **Enterprise (self-host)** — SSO/OIDC group ACL, session transfer/handoff, optional VPN tunnel (feature-gated), TOTP 2FA, support codes
- **Plugin system** — signed, permission-gated session plugins (metrics overlay, collaboration; AI/printing stubs gated)
- **Self-hostable relay** — 9-digit device IDs, WebRTC signaling, TURN bootstrap, device registry, automation API
- **Web viewer** — WebCodecs AV1 in the browser, installable PWA + developer Chrome extension source
- **Tuned defaults** — 60 fps, 12 Mbps, 1080p cap, frame-diff skip on static UIs

## Source / Build Support
| Platform | Host | Viewer | Encode | Decode | Client |
|----------|:----:|:------:|--------|--------|--------|
| **macOS** | ✅ | ✅ | VideoToolbox AV1 | VideoToolbox / dav1d | Compose Desktop |
| **Windows** | ✅ | ✅ | Media Foundation H264 | dav1d | Compose Desktop |
| **Linux** | ✅ | ✅ | rav1e / SVT-AV1 | dav1d | Compose Desktop |
| **Android** | ✅ | ✅ | MediaCodec AV1 | MediaCodec | Native (minSdk 26) |
| **iOS** | — | ✅ | — | VideoToolbox / dav1d | Native (iOS 14+) |
| **Web** | — | ✅ | — | WebCodecs AV1 | Browser / PWA / Chrome ext |

VNC & RDP backends run wherever a Compose/JVM viewer exists.

This matrix describes implementations present in source. Signed store/consumer distribution is not published yet; see [distribution status](docs/DISTRIBUTION.md).

## Quick Start

**Prerequisites:** JDK 17 · Gradle 9.5.1 (wrapper) + AGP 9.2.1 · Rust 1.96 · Android SDK + NDK (mobile) · Xcode (iOS/macOS).

```bash
./scripts/build-rust.sh     # build Rust core + generate UniFFI Kotlin bindings
./gradlew :app:desktop:run  # launch the Compose Desktop viewer
```

### Build per platform

```bash
./gradlew :app:desktop:packageDmg          # desktop installer (also packageMsi, packageDeb)
./scripts/build-rust-mobile.sh             # Android JNI + iOS XCFramework + Swift bindings
./gradlew :app:android:assembleDebug       # Android APK
./scripts/demo-web.sh                      # web viewer → http://127.0.0.1:8080
docker compose up --build                  # relay (HTTP :8080 · QUIC :4433)
```

More demos in `scripts/` — `make demo-m2 demo-m3 demo-m4 demo-relay`.

## Architecture

Compose UI / Orbit ViewModels layer over a Rust core bridged via UniFFI:

```
Compose UI (:shared:ui, :app:*) → Domain (:shared:domain)
  → Protocol Engine (:shared:engine, UniFFI) → Connectivity (:shared:connectivity)
  → Rust Core (rust/lumina-*) — capture, AV1 encode, quinn transport, E2EE
```

For the module map, codec pipeline, full security model, and platform matrix, see **[ARCHITECTURE.md](ARCHITECTURE.md)**.

## Roadmap

- ✅ **M1–M4** — scaffold, AV1 speed core, parity (clipboard/files/display), Android host + collab/plugins
- ✅ **M5 web + relay** — browser WebCodecs viewer, PWA, Chrome extension, relay E2EE
- ✅ **Enterprise foundations** — SSO/OIDC, session transfer, VPN tunnel plumbing, TOTP, support codes
- 🔜 **Release polish** — one-click host onboarding, hosted default relay, store distribution, full Compose Web parity, AI/printing plugins beyond stubs

## Contributing & Security

See **[CONTRIBUTING.md](CONTRIBUTING.md)** and **[docs/SECURITY.md](docs/SECURITY.md)**.

## License

MIT OR Apache-2.0 (Rust). Open-core model planned for the cloud relay + pro plugins.
