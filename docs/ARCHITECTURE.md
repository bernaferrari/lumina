# Architecture

Lumina shares an Omarchy (Hyprland) computer with native viewers on desktop,
Android and iOS. The host is a Rust process installed by the Omarchy
integration. The viewers are one Compose Multiplatform application: Kotlin owns
application state, UI and saved computers; Rust, reached through UniFFI, owns
decoding, encrypted transport and native session state.

The product scope and the claims we make about it are in
[POSITIONING.md](POSITIONING.md). The wire protocol and threat model are in
[PROTOCOL.md](PROTOCOL.md); security properties and their limits are in
[SECURITY.md](SECURITY.md).

## Product path

1. `omarchy/` installs the host. `omarchy/install.sh` installs a verified
   `lumina-host-agent` release into `~/.local/bin`, and `lumina-omarchy install`
   adds the bar widget, Omarchy menu entries and private-network firewall rules.
   Sharing runs as a systemd user service controlled from the bar, the desktop
   app or `lumina-host-agent share ...`.
2. `rust/lumina-host-agent` loads its persistent certificate and encrypted trust
   store, checks prerequisites (`lumina-host-agent doctor`) and opens the QUIC
   listener. On Hyprland it captures with wlr screencopy, encodes, and injects
   input through `/dev/uinput`.
3. A viewer pairs by QR code or address, compares the security code with the
   host, and saves the pinned host identity and its own device credential.
4. `shared/connectivity` resolves the saved computer's endpoint (LAN, mDNS,
   Tailscale or a self-hosted relay).
5. `shared/engine` selects a `ProtocolEngine`; the native Lumina engine crosses
   the UniFFI boundary into `rust/lumina-ffi`.
6. Authenticated control and video use separate channels. Omarchy workspace,
   window and application commands (the companion channel) keep working with
   video off.
7. `shared/ui` presents the same session controls on desktop, Android and iOS,
   with layouts adapted to pointer input, touch and available space.

## Host capture and encoding

| Platform | Capture backend |
| --- | --- |
| Hyprland | Direct wlr screencopy (`lumina-capture/src/backend/wlr.rs`, `wlr_shm.rs`); no portal prompt |
| Other Wayland compositors | xdg-desktop-portal ScreenCast over PipeWire (`wayland_portal.rs`) |
| Xorg | xcap's X11 recorder |
| macOS | ScreenCaptureKit (`sck` feature) |
| Windows | DXGI desktop duplication |

`lumina-capture/src/backend/linux.rs` selects the Linux backend from the session
type. The Linux release host is built with CPU H.264 (`linux-software-h264`) and
VA-API (`linux-vaapi`); `--encoder auto` tries the available implementations
with same-codec fallback. An encoder being compiled does not establish that it
is reliable on every GPU. Hosting on other Linux compositors, at the login
screen or headless is not validated.

## Viewers

| Viewer | Shell | Notes |
| --- | --- | --- |
| Desktop (Linux, macOS, Windows) | `app/desktop`, Compose Desktop on the JVM | Frames are presented through `lumina-ffi`'s native presentation surfaces |
| Android | `app/android` | Native libraries built with `scripts/build-rust-mobile.sh` |
| iOS / iPadOS | `app/ios/native`, a SwiftUI app embedding the shared Compose UI (`app/ios`) | On iOS 26 SwiftUI owns navigation and Compose draws each page; earlier versions use Compose navigation |
| Browser (optional) | `app/web` | Static viewer served by the relay or a local gateway, type-checked with TypeScript `checkJs` (`app/web/tsconfig.json`); separate trust boundary (see SECURITY.md) |

The desktop app also connects to VNC, RDP and Sunshine hosts. These are separate
interoperability engines and are not prerequisites for native Omarchy sessions.

On iOS 26, system navigation owns the Settings and Saved computers pages. They
borrow the root Home's HomeViewModel (`NativeHomeModel`) and own one only when no
root Home exists; a page that starts a session pops back to the root. App-lock state is shared across pages,
remains in memory, and is invalidated on backgrounding or PIN changes.

## Kotlin modules

| Module | Responsibility |
| --- | --- |
| `shared/domain` | Models, persistent configuration, saved sessions and credential custody |
| `shared/connectivity` | Discovery, endpoint selection, relay registration and connection policy |
| `shared/engine` | `ProtocolEngine` implementations (Lumina, WebRTC, VNC, RDP, Gliff), the Sunshine client, in-app hosting and the Rust bridge |
| `shared/ui` | Compose navigation, screens, session controls and Orbit ViewModels |
| `shared/network` | Platform networking helpers |
| `shared/plugins` | Session extensions and their lifecycle |
| `app/eventlog` | Shared interaction logs and redacted diagnostics; Gradle module `:shared:eventlog` |
| `app/desktop` | Compose desktop window, invitation routing and platform integration |
| `app/android` | Android application, permissions and host lifecycle |
| `app/ios` | iOS Compose framework consumed by the SwiftUI shell in `app/ios/native` |
| `host-agent` | Kotlin launcher the desktop app uses to start the Rust host |

SessionViewModel delegates features to `viewmodel/session/` controllers.
High-frequency frames, metrics and pointer positions use independent flows;
pointer movement does not publish session state. Layering rules are in
[MODULARITY.md](MODULARITY.md).

## Rust crates

`rust/Cargo.toml` `default-members` is the shipping product set. CI builds and
tests every member with `--workspace`.

| Crate | Status | Responsibility |
| --- | --- | --- |
| `lumina-core` | Product | Protocol records, authorization models and bounded file operations |
| `lumina-crypto` | Product | Transport encryption and authenticated storage envelopes |
| `lumina-transport` | Product | TLS/QUIC, WebRTC, control streams, flow control and transfers |
| `lumina-capture` | Product | Screen, cursor and audio capture backends |
| `lumina-encode`, `lumina-decode` | Product | Video and audio codecs, CPU and hardware |
| `lumina-discovery` | Product | mDNS discovery and advertisement |
| `lumina-ffi` | Product | UniFFI API for the Kotlin apps (modules below) |
| `lumina-host-agent` | Product | Host process: CLI, trust store, capture fanout, viewer admission, control, input, clipboard, files, companion controls, updates |
| `lumina-relay` | Product | Self-hosted signaling, authenticated enrollment, support codes and durable registry |
| `lumina-vnc`, `lumina-rdp`, `lumina-sunshine` | Product | Interoperability clients |
| `lumina-gliff` | Product | Gliff wire client over SSH (linked by `lumina-ffi` for `GliffProtocolEngine`; built with `--workspace` and any `lumina-ffi` build). Android and iOS support H.264 video, input, and text/image clipboard; audio and file transfer are unsupported, recording and companion controls are unavailable, manual image clipboard send updates the remote clipboard directly, and desktop remains disabled. Gliff uses the host GPU capture path by default; a per-profile software-capture switch explicitly requests SHM capture and CPU video for GPU-loss recovery |
| `lumina-web-gateway`, `lumina-vnc-gateway` | Optional | Bridges for the browser viewer |
| `lumina-moq` | Experimental | Media over QUIC transport. Viewers offer and use it only in developer mode (a stored MoQ choice negotiates as Auto otherwise); the host publishes only with an explicit `--moq-relay` |

The host entry point delegates to separate modules: CLI definitions (`cli.rs`),
trust custody (`trust_store.rs`, with its wrapping key in `trust_key.rs`),
first-contact requests (`access_request.rs`), capture fanout, viewer admission,
input, clipboard, files (`file_ops.rs`, `private_paths.rs`) and companion
actions. Direct QUIC, relay WebRTC and MoQ control-only sessions share one
control dispatcher (`control.rs`); `control_transport.rs` holds the
transport-specific edge. Integration fixtures live in `main_tests.rs`.

### `lumina-ffi` modules

| Module | Role |
| --- | --- |
| `lib.rs` | Module index and UniFFI re-exports |
| `engine/` (`mod.rs`, `state.rs`, `registry.rs`, `control_dispatch.rs`) | Internal registry owning native viewer sessions; legacy free-function `ENGINE` exports were retired in favor of explicit `NativeViewerSession` handles |
| `types.rs`, `errors.rs` | UniFFI records, callbacks and error type |
| `session_api.rs` | Session lifecycle (`connect.rs`, `viewer_session.rs`): explicit `NativeViewerSession` handles, direct QUIC connect/disconnect, display enumeration |
| `webrtc_transport.rs` | WebRTC viewer connection and receive pumps (`webrtc` feature) |
| `moq_transport.rs` | Experimental MoQ viewer with a parallel QUIC control connection |
| `transport_registry.rs` | Bounded ownership of native transports |
| `access_api.rs` | "Ask to connect" requests to computers that are not paired |
| `control_api.rs` | Control-plane sends: input, clipboard, collaboration, audio, viewer video |
| `companion_api.rs` | Omarchy companion requests correlated with their responses |
| `pumps/` (`mod.rs`, `encoded.rs`, `frame.rs`, `control.rs`), `viewer_pump.rs` | Frame, encoded-packet, metrics and control receive loops; decrypt and decode admission |
| `pump_guard.rs` | Panic containment for pump threads: a panicking callback retires its transport |
| `video_recovery.rs`, `reference_chain.rs` | Per-viewer decoder recovery and reference-chain tracking |
| `vpx_decode.rs` | Instance-owned decode for mobile and software paths |
| `presentation.rs`, `present_views.rs`, `present_c.rs`, `frame_c.rs` | Native presentation surfaces, generation-checked view handles (`lumina_core::ffi_boundary::HandleRegistry`) and the C ABI used by the desktop renderer |
| `audio.rs` | Per-session audio decoder state |
| `file_api.rs`, `file_tasks.rs` | Remote file browser and bounded transfer state |
| `received_file.rs`, `received_folder.rs`, `received_catalog.rs` | Authenticated local custody of completed downloads |
| `secret.rs` | At-rest credential AEAD (ChaCha20-Poly1305) |
| `host.rs`, `host_packets.rs` | In-app host driven by `HostSessionManager` when an app shares its own screen; bounded packet and input queues |
| `discovery.rs` | mDNS and VNC host discovery and advertisement |
| `tunnel.rs` | Viewer-side SOCKS5 proxy tunnels over an authenticated QUIC session |
| `sunshine_api.rs` | Sunshine sessions, independent of the Lumina transport |
| `vnc.rs`, `vnc_sftp.rs`, `rdp.rs`, `rdp_sftp.rs`, `gliff.rs` | VNC, RDP (with SFTP file access) and Gliff-over-SSH sessions |
| `runtime_identity.rs` | Native build identity checked before the rest of the API is used |

## Security boundaries

- Saved pairings pin the host certificate and use independent, revocable device
  credentials.
- Unpaired connection requests (`--ask-to-connect`) are opt-in. The owner
  compares a six-digit code from a commit-then-reveal exchange and chooses view
  only, full control, or full control with files; the prompt defaults to
  decline. Approval never grants administration, system controls or tunnels.
- Effective permissions intersect host policy and the device's stored scopes.
- Remote file operations follow one path policy that refuses anything outside
  home, hidden paths, Lumina state and known secret stores, and never writes
  startup locations.
- The host trust store is authenticated ciphertext whose wrapping key lives in
  the OS secret store (macOS Keychain, Linux Secret Service) or a separate
  private file. Viewer credentials use platform-backed key custody.

Details, including relay trust, are in [SECURITY.md](SECURITY.md) and
[PROTOCOL.md](PROTOCOL.md).

## Relay

The relay is optional: LAN and Tailscale connections need no server. To connect
by Lumina ID across the internet, run your own relay from `deploy/`:

```sh
docker compose -f deploy/compose.yml up --build          # local development
docker compose -f deploy/compose.yml --profile moq up --build  # adds the experimental MoQ relay
./scripts/onboard-relay-prod.sh                          # production configuration
```

New enrollment requires a verified OIDC identity or `RELAY_REGISTRATION_TOKEN` in
an Authorization bearer header. Existing devices refresh using their own token.
`RELAY_ALLOW_OPEN_REGISTRATION=1` is an explicit developer opt-in; do not enable
it on a public relay. Without `RELAY_TLS_CERT`/`RELAY_TLS_KEY` the relay serves
plain HTTP only on loopback unless `--insecure-http` (`RELAY_INSECURE_HTTP=1`)
is set for a TLS-terminating proxy; the development compose file publishes it on
`127.0.0.1:8080`. The relay bounds concurrent requests, request duration,
per-address rates and aggregate traffic. See [deploy/README.md](../deploy/README.md)
and [DISTRIBUTION.md](DISTRIBUTION.md).

## Toolchain

| Tool | Version | Source |
| --- | --- | --- |
| Rust | stable | `rust-toolchain.toml`. Minimum `rust-version` in `rust/Cargo.toml` is 1.99 |
| Rust edition | 2024 | Product workspace and fuzz harness; vendored dependencies retain their own editions |
| Gradle | 9.9.1 | `gradle/wrapper/gradle-wrapper.properties` |
| Android Gradle Plugin | 9.4.1 | `gradle/libs.versions.toml` |
| Kotlin | 2.4.21 | `gradle/libs.versions.toml` |
| Compose Multiplatform | 1.13.0-rc01 | `gradle/libs.versions.toml` |
| JDK | 17 | `jvmToolchain(17)` in the module build files |
| Android SDK | minSdk 26, targetSdk 36, compileSdk 37 | `gradle/libs.versions.toml` |

## Release and verification

Linux host updates use signed, versioned GitHub Release artifacts. Installation
and updates preserve identity and trust, wait for active sessions to finish, and
keep rollback evidence. macOS publishing remains gated until distribution
signing and notarization credentials are configured. See [updates.md](updates.md)
and [DISTRIBUTION.md](DISTRIBUTION.md).

CI (`.github/workflows/ci.yml`) runs Miri state/memory checks, Rust workspace
tests and lint on Linux, macOS and Windows, a headless end-to-end session loop
(real host agent and `lumina-ffi` viewer over loopback; see
[CONTRIBUTING.md](CONTRIBUTING.md#end-to-end-session-loop)), short runs of every
fuzz target, a Rust feature matrix, shared Kotlin
tests, iOS Kotlin and Swift shell tests, Android lint and release assembly, a
relay smoke test, web viewer tests and TypeScript `checkJs` verification, a macOS package dry run, dependency scanning
and installer/packaging regressions.
Hardware acceptance and sustained-use results are separate evidence: fixture
scripts cannot prove capture stability, physical-device performance or release
readiness. See [CAPABILITY_EVIDENCE.md](CAPABILITY_EVIDENCE.md) and
[QUALITY_SCORECARD.md](QUALITY_SCORECARD.md).
