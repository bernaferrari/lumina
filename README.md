<p align="center">
  <img src="app/web/icons/icon-192.png" width="96" height="96" alt="Lumina app icon">
</p>

<h1 align="center">Lumina</h1>

<p align="center">
  <strong>Omarchy, anywhere.</strong><br>
  Your Omarchy desktop from your phone, another laptop or a browser.<br>
  Made for Hyprland, private by default, and dressed in your theme.
</p>

<p align="center">
  <a href="https://github.com/bernaferrari/luminaflex/actions/workflows/ci.yml"><img src="https://github.com/bernaferrari/luminaflex/actions/workflows/ci.yml/badge.svg" alt="CI status"></a>
  <a href="rust-toolchain.toml"><img src="https://img.shields.io/badge/Rust-1.99-000000?logo=rust" alt="Rust 1.99"></a>
  <a href="https://kotlinlang.org/docs/multiplatform.html"><img src="https://img.shields.io/badge/Kotlin-Multiplatform-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin Multiplatform"></a>
  <a href="#status"><img src="https://img.shields.io/badge/status-engineering%20beta-F4B400" alt="Engineering beta"></a>
</p>

<p align="center">
  <img src="website/public/shots/deck-live-tokyo-night.webp" width="720" alt="A live Omarchy session in Lumina, in the Tokyo Night theme">
</p>

> [!IMPORTANT]
> Lumina is an engineering beta. Everything below is implemented in this
> repository, but there are no signed installers or app-store builds yet:
> you build it from source. See [Status](#status).

## Why Lumina

### It works on Hyprland. Most remote desktops don't.

| Tool | Hosting a Hyprland / Wayland desktop, per its own documentation |
|---|---|
| AnyDesk | Incoming sessions require Xorg. |
| RustDesk | Wayland support is experimental, and it needs a portal Hyprland doesn't provide. |
| TeamViewer | Experimental, compositor by compositor. |
| **Lumina** | Captures through Hyprland's own screencopy: no portal prompt, no XWayland, no monitor chooser. |

Sources are linked in the [competitor research](docs/research/remote-desktop-competitors.md).

### It understands your desktop, not just its pixels.

Other tools send a picture and a mouse. Lumina also talks to Hyprland, so it knows your
workspaces, windows, keybinds, the Omarchy menu, your theme and your notifications.

- **On a phone, that's the difference between usable and not.** Tap a workspace, tap a
  window, swipe to the next one. No pinching to find a 2-pixel target.
- **The windows in the picture are real.** Rest a finger on one and it lifts: drop it on
  another to swap, carry it to the edge to change workspace, pinch to resize, or drop it on
  Close. You see where it lands before you let go.
- **Desktop control works without the picture.** It runs on its own small, authenticated
  channel, so it keeps working with video off or on a weak connection.
- **The phone sends actions, never commands.** "Focus this window" is checked against the
  live desktop by the host before anything happens.

<p align="center">
  <img src="website/public/shots/phone-deck.webp" width="230" alt="Lumina on a phone: the phone Waybar with the Omarchy menu, workspace and focused window">
  &nbsp;
  <img src="website/public/shots/phone-deck-windows.webp" width="230" alt="Every window, grouped by workspace">
  &nbsp;
  <img src="website/public/shots/phone-deck-keyboard.webp" width="230" alt="The keyboard with Super, Ctrl and Alt">
</p>

### Developer installation from source

```bash
curl -fsSL https://raw.githubusercontent.com/bernaferrari/luminaflex/main/omarchy/install.sh | bash
```

It builds Lumina from source (there are no binary releases yet), checks the machine, and
sets up the bar. This developer route tracks `main`; a versioned alpha package is not yet published.
Run it again to update. If input permission is missing, it reports what remains and asks
you to run `lumina-omarchy setup-input`, then log out and back in. [Read the script](omarchy/install.sh).

- A Lumina widget in Omarchy's bar, beside Tailscale: sharing on or off, who is
  watching, a QR code to scan with your phone, and the address to type instead.
- Omarchy menu entries: **Trigger › Share › Screen** and **Setup › Lumina**.
- Firewall rules for your own networks and Tailscale only, whichever you install first.

No browser admin page, no certificate warning, no PIN to retype. Details in
[omarchy/README.md](omarchy/README.md).

### Private by default.

- No account and no vendor cloud.
- End-to-end encrypted over QUIC, with each computer's identity pinned when you pair.
- Tailscale works as-is. Away from it, a 9-digit Lumina ID goes through a connection
  server you run yourself.
- Open source, in Rust and Kotlin.

### It looks like Omarchy, because it is.

All 22 Omarchy themes, and on an Omarchy machine Lumina follows the current theme live.
It's keyboard-first: Ctrl+Alt+Space searches windows and actions, and Ctrl+Alt+1–9
switches workspaces.

## Everywhere else, too

One app on every platform. The table describes what's implemented in this repository,
not store availability.

| Platform | Share it | Connect from it | Media path |
|---|:---:|:---:|---|
| **Omarchy / Hyprland** | ✓ | ✓ | Hyprland screencopy · software AV1 |
| **macOS** | ✓ | ✓ | ScreenCaptureKit · VideoToolbox |
| **Windows** | ✓ | ✓ | DXGI · Media Foundation |
| **Android** | ✓ | ✓ | MediaProjection · MediaCodec |
| **iOS** | — | ✓ | VideoToolbox / dav1d |
| **Web** | — | ✓ | WebCodecs, as an installable app |

Other Linux compositors use a portal/PipeWire backend that is not yet validated. The
desktop app also connects to existing **RDP** and **VNC** machines, and works next to
**Sunshine** if you already run it. The full breakdown is in the
[architecture platform matrix](docs/ARCHITECTURE.md#6-platform-matrix).

## Get started

### Prerequisites

- JDK 17
- Rust 1.99, pinned by [`rust-toolchain.toml`](rust-toolchain.toml)
- The checked-in Gradle wrapper; no system Gradle needed
- Android SDK/NDK or Xcode only for those targets; Docker only for the connection server

Linux capture and codec packages are listed in the
[development environment guide](docs/CONTRIBUTING.md#development-environment).

### Share an Omarchy computer

```bash
curl -fsSL https://raw.githubusercontent.com/bernaferrari/luminaflex/main/omarchy/install.sh | bash
```

After the prerequisite checks pass, click Lumina in the bar, turn sharing on, and scan the code with your phone.
If setup needs attention, follow the installer’s instructions and run `lumina-omarchy check` again. The
[Omarchy host guide](docs/omarchy-host.md) covers diagnostics, virtual input and
current limits.

### Connect to it

```bash
git clone https://github.com/bernaferrari/luminaflex.git && cd luminaflex
./gradlew :app:desktop:run             # the desktop app (macOS, Windows, Linux)
make android                           # the Android app
./scripts/demo-web.sh                  # the browser app
```

In Lumina, choose **Add computer**. Pick it from **nearby**, type its address or
Lumina ID, or scan the QR code from the bar widget. You confirm its security code
the first time; after that it's one click.

### Common commands

| Goal | Command |
|---|---|
| Run the desktop app | `make desktop` |
| Build the Android debug app | `make android` |
| Run the browser app | `./scripts/demo-web.sh` |
| Start a development connection server | `make relay` |
| Build a desktop installer | `make package-desktop` |
| Build Android and iOS native libraries | `./scripts/build-rust-mobile.sh` |
| Check documentation links | `make docs-check` |
| Run the complete local test gate | `make test` |
| Reclaim Rust build disk | `make rust-prune` |

Android JNI libraries, iOS XCFrameworks and app packages are build outputs and are not
committed. The development connection server listens on HTTP `:8080` and QUIC `:4433`;
production needs HTTPS, TURN and your own secrets
([self-hosting guide](docs/DISTRIBUTION.md#self-host-relay-operators)).

## How it's built

```mermaid
flowchart LR
    Client["Desktop · Android · iOS · Web"] --> UI["Compose UI · Orbit state"]
    UI --> Domain["Domain · persistence · policy"]
    UI --> Engine["Protocol engine"]
    Engine --> FFI["UniFFI bridge"]
    FFI --> Native["Rust capture · codecs · crypto · transport"]
    Engine --> Protocols["QUIC · WebRTC · VNC · RDP · MoQ"]
    Native <--> Relay["Self-hosted connection server"]
```

- [`app/`](app): desktop, Android, iOS and web entry points.
- [`shared/`](shared): Kotlin Multiplatform domain, engine, connectivity and Compose UI.
- [`rust/`](rust): capture, codecs, crypto, transports, the host agent and the
  connection server.
- [`omarchy/`](omarchy): the Omarchy bar widget and installer.
- [`website/`](website): the landing page. [`docs/videos/`](docs/videos): the launch film, built
  from real app renders.

Start with the [repository map](docs/REPOSITORY_MAP.md), then
[Architecture](docs/ARCHITECTURE.md) for the session lifecycle and protocol flow.

## Security

Native sessions use authenticated ephemeral X25519 key exchange, HKDF-SHA256 and
separate ChaCha20-Poly1305 keys for control, video and audio. Credentials are sealed at
rest with platform-backed key storage where available. Browser paths have different
forward-secrecy properties depending on the gateway; read [Security](docs/SECURITY.md)
before running a public connection server or web viewer.

Report vulnerabilities through GitHub's private
[security advisory form](https://github.com/bernaferrari/luminaflex/security/advisories/new),
not a public issue.

## Honest claims

Lumina doesn't say it's faster than RustDesk, AnyDesk or anything else until a matched
test shows it. Claims need evidence, and the gates are in the repository:

```bash
make test       # formatting, dependency policy, Rust/Kotlin/web tests
make quality-9  # engineering gate plus runtime and evidence checks
```

A local pass isn't physical-device or off-site evidence. The
[quality scorecard](docs/QUALITY_SCORECARD.md),
[capability manifest](docs/CAPABILITY_EVIDENCE.md),
[latency bakeoff](docs/LATENCY_BAKEOFF.md) and [WAN soak](docs/WAN_SOAK.md) say exactly
what has and hasn't been measured. The [positioning notes](docs/POSITIONING.md) list every
public claim with its source.

## Status

[Release updates](docs/updates.md) use signed GitHub Releases: the Linux sharing
host waits for sessions to end and preserves pairing; macOS packages embed
Sparkle. macOS publishing requires Developer ID signing and notarization credentials.

Native clients, host and viewer flows, the connection server, the browser app and the
Omarchy integration all exist in source and are under active development. The supported
path today is building from source, plus local unsigned packaging. Still to do: signing
and notarization, store builds, a packaged iOS app, hosted infrastructure, login-screen
and headless hosting, and wider physical and off-site validation.

## Contributing

Start with [Contributing](docs/CONTRIBUTING.md) for setup, the test matrix, UniFFI
regeneration, style rules and the pull-request checklist. The
[contributor/operator guide](docs/CONTRIBUTOR_OPERATOR_GUIDE.md) covers module
boundaries, safe host operation, diagnostics privacy and evidence rules. Protocol,
crypto, credential and connection-server changes should begin with
[Architecture](docs/ARCHITECTURE.md) and [Security](docs/SECURITY.md).

## License

Lumina is licensed under the [MIT License](LICENSE).

Third-party code keeps its original license. The Sunshine adapter includes
[Apache-licensed Starfire code](rust/lumina-sunshine/NOTICE-STARFIRE), and the
browser VNC viewer uses [MPL-licensed noVNC](app/web/src/vendor/novnc-LICENSE.txt).
Contributions are accepted under the same terms.
