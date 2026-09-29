<p align="center">
  <img src="app/web/icons/icon-192.png" width="96" height="96" alt="Lumina app icon">
</p>

<h1 align="center">Lumina</h1>

<p align="center">
  <strong>Fast, private remote access from one focused app.</strong><br>
  Connect to another computer, share this one, or use an existing RDP or VNC host.
</p>

<p align="center">
  <a href="https://github.com/bernaferrari/luminaflex/actions/workflows/ci.yml"><img src="https://github.com/bernaferrari/luminaflex/actions/workflows/ci.yml/badge.svg" alt="CI status"></a>
  <a href="rust-toolchain.toml"><img src="https://img.shields.io/badge/Rust-1.96-000000?logo=rust" alt="Rust 1.96"></a>
  <a href="https://kotlinlang.org/docs/multiplatform.html"><img src="https://img.shields.io/badge/Kotlin-Multiplatform-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin Multiplatform"></a>
  <a href="#project-status"><img src="https://img.shields.io/badge/status-engineering%20beta-F4B400" alt="Engineering beta"></a>
</p>

> [!IMPORTANT]
> Lumina is an engineering beta, not a published consumer release. The
> product is implemented in source, but signed installers, app-store builds,
> and a hosted public relay are not available yet. See
> [Project status](#project-status) and [Distribution](docs/DISTRIBUTION.md).

## Why Lumina

Remote desktop software should feel immediate without asking users to trade
away privacy or control. Lumina is built around four ideas:

- **A native media path.** Rust handles capture, codecs, encryption, and
  transport; the UI stays responsive and platform-aware.
- **One clear interaction model.** The same product can connect outward or
  share the current computer, with common settings and session controls.
- **Self-hosting is first-class.** Direct QUIC, local discovery, private
  networks, and an operator-owned relay are supported without a mandatory
  vendor cloud.
- **Claims require evidence.** Latency and efficiency are measured with
  repeatable gates; a successful build is never presented as proof that the
  product beats a competitor.

## What works today

| Use case | Included capabilities |
|---|---|
| **Connect to a computer** | Nearby discovery, direct address, 9-digit relay ID, adaptive quality, multiple displays, clipboard, files, audio, and session recording |
| **Share this computer** | Permission-guided host setup, authenticated access, access policies, privacy controls, and reconnect handling |
| **Use existing machines** | RDP and VNC connections from the desktop client |
| **Connect from a browser** | PWA/browser viewer with WebCodecs and a Chrome extension source tree |
| **Operate your own service** | Self-hosted relay, device registry, TURN bootstrap, OIDC/SSO foundations, TOTP, support codes, and session handoff |

### Platform matrix

The table describes implementations in this repository—not store availability
or signed release status.

| Platform | Host | Viewer | Main media path | Client |
|---|:---:|:---:|---|---|
| **macOS** | ✓ | ✓ | ScreenCaptureKit · VideoToolbox | Compose Desktop |
| **Windows** | ✓ | ✓ | DXGI · Media Foundation | Compose Desktop |
| **Linux** | Preview | ✓ | Hyprland screencopy / portal / X11 · software AV1 | Compose Desktop |
| **Android** | ✓ | ✓ | MediaProjection · MediaCodec | Native, minSdk 26 |
| **iOS** | — | ✓ | VideoToolbox / dav1d decode | Native, iOS 15+ |
| **Web** | — | ✓ | WebCodecs | Browser / PWA |

RDP and VNC are available on the Compose/JVM desktop targets. The full codec
and transport breakdown lives in the
[architecture platform matrix](ARCHITECTURE.md#6-platform-matrix).

The first Linux host target is **Omarchy / Hyprland**. See the
[host setup and validation guide](docs/omarchy-host.md) for prerequisites,
`--doctor` diagnostics, virtual input access, and current limitations.

## Try it from source

### Prerequisites

- JDK 17
- Rust 1.96, pinned by [`rust-toolchain.toml`](rust-toolchain.toml)
- The checked-in Gradle wrapper—no system Gradle installation is needed
- Platform SDKs only for the targets you build: Android SDK/NDK or Xcode
- Docker only if you run the relay

Linux capture and codec packages are listed in the
[development environment guide](CONTRIBUTING.md#development-environment).

### Run the desktop app

```bash
git clone https://github.com/bernaferrari/luminaflex.git
cd lumina

./scripts/build-rust.sh
./gradlew :app:desktop:run
```

The first command builds the Rust core and generates the UniFFI Kotlin
bindings. Android native libraries are built when `cargo-ndk` is installed and
otherwise skipped.

To connect two machines:

1. Open **Share this computer** on the host and complete its permission setup.
2. On the viewer, choose **Find nearby devices** or enter the host address or
   relay ID.
3. Approve the connection and control the remote desktop.

For access beyond the local network, follow the
[self-hosted relay guide](docs/DISTRIBUTION.md#self-host-relay-operators).

### Common commands

| Goal | Command |
|---|---|
| Run the desktop app | `make desktop` |
| Build the Android debug app | `make android` |
| Start the development relay | `make relay` |
| Run the browser viewer | `./scripts/demo-web.sh` |
| Build a desktop installer | `make package-desktop` |
| Build Android and iOS native libraries | `./scripts/build-rust-mobile.sh` |
| Check documentation contracts | `make docs-check` |
| Run the complete local test gate | `make test` |
| Reclaim Rust build disk while keeping release artifacts | `make rust-prune` |

Android JNI libraries, iOS XCFrameworks, and app packages are generated build
outputs and are not committed. `make android` builds native inputs and Kotlin
bindings before packaging locally. CI builds both Android ABIs from source
before assembling the app; distribute packages through release artifacts.

The development relay listens on HTTP `:8080` and QUIC `:4433`. Production
deployment requires HTTPS, TURN configuration, and operator-owned secrets.

## How it is built

```mermaid
flowchart LR
    Client["Desktop · Android · iOS · Web"] --> UI["Compose UI · Orbit state"]
    UI --> Domain["Domain · persistence · policy"]
    UI --> Engine["Protocol engine"]
    Engine --> FFI["UniFFI bridge"]
    FFI --> Native["Rust capture · codecs · crypto · transport"]
    Engine --> Protocols["QUIC · WebRTC · VNC · RDP · MoQ"]
    Native <--> Relay["Self-hosted relay"]
```

- [`app/`](app) contains the desktop, Android, iOS, and web entry points, plus
  `app/eventlog` (shared session-event logging, wired as the Gradle module
  `:shared:eventlog`).
- [`host-agent/`](host-agent) — Kotlin launcher for the headless Rust host agent.
- [`shared/`](shared) contains the KMP domain, engine, connectivity, eventlog,
  plugins, and Compose UI modules.
- [`rust/`](rust) contains native capture, codecs, crypto, transports, relay,
  and FFI crates.

Read the concise [repository map](docs/REPOSITORY_MAP.md) for module/build/
deployment boundaries, then [Architecture](ARCHITECTURE.md) for the session
lifecycle, protocol flow, and platform implementations.

## Security model

Native Lumina sessions use authenticated ephemeral X25519 key exchange,
HKDF-SHA256 key derivation, and independent ChaCha20-Poly1305 keys for control,
video, and audio. Credentials are sealed at rest with platform-backed key
custody where available.

Browser paths have different forward-secrecy properties depending on the
gateway and fallback in use. Review [Security](docs/SECURITY.md) before
deploying a public relay or web viewer.

Report vulnerabilities through GitHub's private
[security advisory form](https://github.com/bernaferrari/luminaflex/security/advisories/new),
not a public issue.

## Quality bar

```bash
make test       # formatting, dependency policy, and Rust/Kotlin/web tests
make quality-9  # engineering gate plus runtime and evidence checks
```

These are local gates. A local pass does not establish that the current CI run
passed, and neither a compile nor an emulator/simulator observation substitutes
for physical-device, off-site-network, packaged-iOS, or signed-distribution
evidence. The status badge above is a link to the CI service, not a retained
release-evidence record. Use the [contributor/operator guide](docs/CONTRIBUTOR_OPERATOR_GUIDE.md)
for the exact local evidence commands and their limits.

| Evidence | Guide |
|---|---|
| Release-quality scorecard | [Quality scorecard](docs/QUALITY_SCORECARD.md) |
| Platform capability and evidence status | [Capability/evidence manifest](docs/CAPABILITY_EVIDENCE.md) |
| Controlled latency comparison | [Latency bakeoff](docs/LATENCY_BAKEOFF.md) |
| Loss, recovery, and long-session behavior | [WAN soak testing](docs/WAN_SOAK.md) |
| Media over QUIC verification | [MoQ smoke testing](docs/MOQ_SMOKE.md) |

## Project status

The native clients, host and viewer flows, self-hosted relay, browser viewer,
and major session capabilities exist in source and are actively developed.
The supported workflow in this repository is a source build plus local,
unsigned packaging. Remaining release work includes signing and notarization,
store delivery, a packaged iOS app shell, hosted infrastructure, and broader
physical/off-site validation.

This repository deliberately does not claim that Lumina is faster than
RustDesk, AnyDesk, or another product until controlled results support that
statement. The [quality scorecard](docs/QUALITY_SCORECARD.md) defines the bar.

## Contributing

Start with [Contributing](CONTRIBUTING.md) for exact setup commands, the test
matrix, UniFFI regeneration, style rules, and the pull-request checklist. The
[contributor/operator guide](docs/CONTRIBUTOR_OPERATOR_GUIDE.md) documents
module boundaries, safe host operation, diagnostics privacy, and evidence rules.
Protocol, crypto, credential, and relay changes should also begin with
[Architecture](ARCHITECTURE.md) and [Security](docs/SECURITY.md).

## License

Licensed, at your option, under the [Apache License 2.0](LICENSE-APACHE) or the
[MIT License](LICENSE-MIT). Contributions are accepted under the same terms.
