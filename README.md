<p align="center">
  <img src="app/web/icons/icon-192.png" width="96" height="96" alt="Lumina app icon">
</p>

<h1 align="center">Lumina</h1>

<p align="center">
  <strong>Omarchy, anywhere.</strong><br>
  Your desktop from your phone, another computer or a browser.<br>
  Made for Hyprland. Private by default. In your theme.
</p>

<p align="center">
  <a href="https://github.com/bernaferrari/lumina/actions/workflows/ci.yml"><img src="https://github.com/bernaferrari/lumina/actions/workflows/ci.yml/badge.svg" alt="CI status"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-7F52FF" alt="MIT license"></a>
  <a href="https://kotlinlang.org/docs/multiplatform.html"><img src="https://img.shields.io/badge/Kotlin-Multiplatform-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin Multiplatform"></a>
  <a href="rust-toolchain.toml"><img src="https://img.shields.io/badge/Rust-1.99-000000?logo=rust" alt="Rust 1.99"></a>
</p>

<p align="center">
  <img src="website/public/screenshots/session-menu.webp" width="720" alt="Lumina on macOS connected to Omarchy, with the native menu open">
</p>

## A remote desktop that understands your desktop

Lumina combines screen sharing with real controls for your Omarchy computer.
Switch workspaces, find a window, open an app or use the Omarchy menu directly
from your phone. The controls stay useful with video turned off.

- **Workspaces and windows.** Tap to focus, swipe between windows, or lift a window
  from the picture and drop it to swap, move, resize or close it.
- **Keyboard and mouse.** Type with your phone keyboard, send text, use desktop
  shortcuts, or control the pointer with touch and trackpad modes.
- **Apps and commands.** Use the host's menus and your own action deck without
  navigating tiny controls in a screenshot.
- **File transfer.** Move files between your devices within an authenticated session.
- **Your theme, everywhere.** Lumina follows the Omarchy host's theme, with support
  for all 22 built-in themes.
- **Private connections.** Pair with a QR code, verify the computer's security code,
  and reconnect using its saved identity. No account is required.

<p align="center">
  <img src="website/public/screenshots/phone-session.webp" width="230" alt="Omarchy controls on a phone">
  &nbsp;
  <img src="website/public/screenshots/phone-windows.webp" width="230" alt="Windows grouped by workspace">
  &nbsp;
  <img src="website/public/screenshots/phone-keyboard.webp" width="230" alt="Remote keyboard with desktop modifiers">
</p>

## Get started

### 1. Install the Omarchy host

Run this on the computer you want to control:

```bash
curl -fsSL https://raw.githubusercontent.com/bernaferrari/lumina/main/omarchy/install.sh | bash
```

The installer verifies and installs the latest stable Linux package, checks capture and input permissions, and adds
Lumina to your Omarchy bar and menu. Click the bar icon to turn sharing on and
show your pairing code. If setup needs attention, it explains the remaining step;
`lumina-omarchy check` checks readiness again.

This command needs a public repository and a published stable host release; it
never falls back to an unverified download. Until a stable release is published,
build the host from `main` explicitly:

```bash
curl -fsSL https://raw.githubusercontent.com/bernaferrari/lumina/main/omarchy/install.sh | LUMINA_INSTALL_FROM_SOURCE=1 bash
```

From a checkout, `omarchy/bin/lumina-omarchy install` adds only the bar, menu and
firewall integration.

See the [Omarchy setup guide](omarchy/README.md) for input permissions, firewall
rules, removal and command-line controls. The [host guide](docs/omarchy-host.md)
covers capture configuration and troubleshooting.

### 2. Open Lumina on your other device

The apps can currently be built from source. Versioned packages are distributed
through [GitHub Releases](https://github.com/bernaferrari/lumina/releases) when
published; macOS distribution requires signing and notarization.

```bash
git clone https://github.com/bernaferrari/lumina.git
cd lumina

# Build the desktop native runtime, then open the app
SKIP_MOBILE=1 ./scripts/build-rust.sh debug
./gradlew :app:desktop:run -Plumina.nativeProfile=debug --max-workers=2
```

For Android, `make android` builds the native libraries, bindings and a debug APK
(`./gradlew :app:android:installDebug` installs it on a connected device). For
iPhone and iPad, follow the [iOS guide](app/ios/native/README.md)
(`./scripts/build-ios-app.sh simulator` or `device`). The optional browser viewer
runs locally with `./scripts/demo-web.sh`. Build prerequisites are listed in
[Contributing](docs/CONTRIBUTING.md#development-environment).

### 3. Pair and connect

Choose **Add computer** and scan the code from Omarchy's bar. You can also select a
nearby computer or enter its address. Confirm the security code on the host for
first-time access; Lumina remembers the pairing for subsequent connections.

Use the same network or your existing **Tailscale** network. Connecting by Lumina
ID outside those networks requires a [self-hosted connection server](docs/DISTRIBUTION.md#self-host-relay-operators).

What changed in each release is recorded in the [changelog](CHANGELOG.md).

## Updates without losing your pairing

The Omarchy bar and **Settings → Updates** check signed releases from GitHub.
Linux automatic installation is optional and waits until all connections end,
including control-only sessions and file transfers. Pairing and host settings are
retained, with rollback if the new host cannot start.

macOS packages use Sparkle for native update checks and explicit installation.
Viewing and sharing sessions block app updates. See [Release updates](docs/updates.md)
for publishing, supported packages and signing requirements.

## Platforms and connections

Omarchy/Hyprland is the primary host experience. The repository also contains
native host and viewer implementations for other platforms:

| Platform | Share a screen | Connect to a computer |
| --- | :---: | :---: |
| Omarchy / Hyprland | ✓ | ✓ |
| macOS | ✓ | ✓ |
| Windows | ✓ | ✓ |
| Android | ✓ | ✓ |
| iPhone / iPad | — | ✓ |
| Browser | — | ✓ |

Platform implementations have different validation and packaging coverage; this
is not a claim of app-store availability. Other Linux compositors, login-screen
and headless hosting need further validation. See the
[distribution boundaries](docs/DISTRIBUTION.md) and
[capability evidence](docs/CAPABILITY_EVIDENCE.md) for the supported scope.

The desktop app also includes **VNC**, **RDP** and **Sunshine** connections.
Native Omarchy controls and streaming are independent, so you can use the controls
without a screen stream.

## Built with Kotlin and Rust

Kotlin Multiplatform shares the app's domain, state and Compose UI. Rust handles
capture, encoding, transport and cryptography through UniFFI. Host actions are
validated against the live desktop before execution.

| Directory | Contents |
| --- | --- |
| [`app/`](app) | Desktop, Android, iOS and browser entry points |
| [`shared/`](shared) | Kotlin Multiplatform UI, domain and engine |
| [`rust/`](rust) | Native engine, host agent and connection server |
| [`omarchy/`](omarchy) | Bar integration and host installer |
| [`website/`](website) | Product website |
| [`docs/`](docs) | Guides, architecture, validation and launch assets |

Start with the [repository map](docs/REPOSITORY_MAP.md) or
[architecture guide](docs/ARCHITECTURE.md).

## Development

| Task | Command |
| --- | --- |
| Run the desktop app | `make desktop` |
| Desktop with Compose Hot Reload | `./gradlew :app:desktop:hotRunDesktop --auto --max-workers=2` |
| Build Android | `make android` |
| Run the browser app | `./scripts/demo-web.sh` |
| Build a desktop package | `make package-desktop` |
| Run local tests | `make test` |
| Check documentation links | `make docs-check` |
| Reclaim Rust build space | `make rust-prune` |

JDK 17, Rust 1.99 and the checked-in Gradle wrapper are required. Android and iOS
builds additionally need their platform SDKs. Native libraries and app packages
are generated outputs; they are not checked into Git.

See [Contributing](docs/CONTRIBUTING.md) for setup and the test matrix, and the
[contributor/operator guide](docs/CONTRIBUTOR_OPERATOR_GUIDE.md) for module
boundaries and host operation. Runtime validation and measured performance are
tracked in the [quality scorecard](docs/QUALITY_SCORECARD.md) and
[latency bakeoff](docs/LATENCY_BAKEOFF.md).

## Security

Native sessions pin the host's identity during pairing and use authenticated
key exchange with separate encrypted channels for control, video and audio.
Saved credentials use platform-backed key storage where available. Browser
connections have different trust boundaries; review the
[security guide](docs/SECURITY.md) before exposing a gateway or connection server.

Report vulnerabilities through the
[private security advisory form](https://github.com/bernaferrari/lumina/security/advisories/new).

## License

[MIT](LICENSE). Third-party components retain their own licenses, including
[Starfire](rust/lumina-sunshine/NOTICE-STARFIRE),
[noVNC](app/web/src/vendor/novnc-LICENSE.txt) and the packaged Sparkle framework.

Release changes are recorded in the [changelog](CHANGELOG.md).
Maintainers use the [release checklist](docs/RELEASE_CHECKLIST.md) before publishing.
