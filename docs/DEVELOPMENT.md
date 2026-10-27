# Developing Lumina

Related: [README](../README.md) · [Contributing](CONTRIBUTING.md) · [Architecture](ARCHITECTURE.md) ·
[Repository map](REPOSITORY_MAP.md) · [Security](SECURITY.md)

## Build the apps from source

Versioned packages are published on [GitHub Releases](https://github.com/bernaferrari/lumina/releases) when
available; macOS distribution requires signing and notarization. To build from a checkout:

```bash
git clone https://github.com/bernaferrari/lumina.git
cd lumina

# Build the desktop native runtime, then open the app
SKIP_MOBILE=1 ./scripts/build-rust.sh debug
./gradlew :app:desktop:run -Plumina.nativeProfile=debug --max-workers=2
```

For Android, `make android` builds the native libraries, bindings and a debug APK
(`./gradlew :app:android:installDebug` installs it on a connected device).

The native runtime (`liblumina_ffi.so`) carries the source revision, version and ABI it was built
from, and the app refuses to connect when they differ from its Kotlin code. Every Android build
checks this first (`:app:android:verifyNativeIdentity`) and stops with the revision each bundled
library came from, so a stale library fails the build instead of the first connection. Rebuild the
libraries after pulling or committing:

```bash
MOBILE_SCOPE=android ./scripts/build-rust-mobile.sh release
```

For UI-only work on an older library, `-Plumina.android.allowStaleNative=true` turns the failure
into a warning; that build still can't connect to a computer. For iPhone and iPad, follow the [iOS guide](../app/ios/native/README.md)
(`./scripts/build-ios-app.sh simulator` or `device`). The optional browser viewer runs locally
with `./scripts/demo-web.sh`. Prerequisites are listed in
[Contributing](CONTRIBUTING.md#development-environment).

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

JDK 17, Rust 1.99 and the checked-in Gradle wrapper are required. Android and iOS builds
additionally need their platform SDKs. Native libraries and app packages are generated outputs;
they are not checked into Git. Release signing for Android comes from Gradle properties or
`LUMINA_ANDROID_*` environment variables, never from files in the repository
(see [`app/android/build.gradle.kts`](../app/android/build.gradle.kts)).

## The Omarchy host from source

Until a stable host release is published, the installer can build the host from `main`:

```bash
curl -fsSL https://raw.githubusercontent.com/bernaferrari/lumina/main/omarchy/install.sh | LUMINA_INSTALL_FROM_SOURCE=1 bash
```

From a checkout, `omarchy/bin/lumina-omarchy install` adds only the bar, menu and firewall
integration. The [Omarchy setup guide](../omarchy/README.md) covers input permissions, firewall
rules, removal and command-line controls; the [host guide](omarchy-host.md) covers capture
configuration and troubleshooting.

## Updates

The Omarchy bar and **Settings → Updates** check signed releases from GitHub. Linux automatic
installation is optional and waits until all connections end, including control-only sessions and
file transfers. Pairing and host settings are retained, with rollback if the new host cannot
start. macOS packages use Sparkle for native update checks and explicit installation; viewing and
sharing sessions block app updates. See [Release updates](updates.md) for publishing, supported
packages and signing requirements, and the [release checklist](RELEASE_CHECKLIST.md) before
publishing.

## Platforms and connections

Omarchy/Hyprland is the primary host experience. The repository also contains native host and
viewer implementations for other platforms:

| Platform | Share a screen | Connect to a computer |
| --- | :---: | :---: |
| Omarchy / Hyprland | ✓ | ✓ |
| macOS | ✓ | ✓ |
| Windows | ✓ | ✓ |
| Android | ✓ | ✓ |
| iPhone / iPad | — | ✓ |
| Browser | — | ✓ |

Platform implementations have different validation and packaging coverage; this is not a claim
of app-store availability. Other Linux compositors, login-screen and headless hosting need further
validation. See the [distribution boundaries](DISTRIBUTION.md) and
[capability evidence](CAPABILITY_EVIDENCE.md) for the supported scope. The desktop app also
includes **VNC**, **RDP** and **Sunshine** connections. Native Omarchy controls and streaming are
independent, so the controls work without a screen stream.

## How the code is laid out

Kotlin Multiplatform shares the app's domain, state and Compose UI. Rust handles capture,
encoding, transport and cryptography through UniFFI. Host actions are validated against the live
desktop before execution.

| Directory | Contents |
| --- | --- |
| [`app/`](../app) | Desktop, Android, iOS and browser entry points |
| [`shared/`](../shared) | Kotlin Multiplatform UI, domain and engine |
| [`rust/`](../rust) | Native engine, host agent and connection server |
| [`omarchy/`](../omarchy) | Bar integration and host installer |
| [`website/`](../website) | Product website |
| [`store-listing/`](../store-listing) | Google Play screenshots, copy and their capture script |
| [`docs/`](.) | Guides, architecture, validation and launch assets |

See [Contributing](CONTRIBUTING.md) for setup and the test matrix, and the
[contributor/operator guide](CONTRIBUTOR_OPERATOR_GUIDE.md) for module boundaries and host
operation. Runtime validation and measured performance are tracked in the
[quality scorecard](QUALITY_SCORECARD.md) and [latency bakeoff](LATENCY_BAKEOFF.md).

## Store screenshots

The Google Play images in `store-listing/` come from the real Android app, connected to a real
Omarchy computer, on a dedicated emulator. The `storeCapture` build type
(`app/android/src/storeCapture`) has its own application ID and seeds two fictional saved
computers; `store-listing/host/` holds the fictional project, notes and web page opened on the
Omarchy desktop for the shots, and `theme.sh`, which switches the computer to a light theme for
the "wears your theme" cards and always switches it back.

```bash
./gradlew :app:android:assembleStoreCapture
adb -s emulator-5574 install -r app/android/build/outputs/apk/storeCapture/android-storeCapture.apk
python3 store-listing/capture-emulator.py --serial emulator-5574 --host user@omarchy.example --address 100.64.0.7:4435 --fresh --forget
PLAYWRIGHT_MODULE=/path/to/node_modules/playwright node store-listing/studio/export.cjs --locale en-US
```

Screenshot Studio (`store-listing/studio/`, synced from its own repository) composes the captures
into the store cards and contact sheets.

## License

[MIT](../LICENSE). Third-party components retain their own licenses, including
[Starfire](../rust/lumina-sunshine/NOTICE-STARFIRE),
[noVNC](../app/web/src/vendor/novnc-LICENSE.txt) and the packaged Sparkle framework. Release
changes are recorded in the [changelog](../CHANGELOG.md).
