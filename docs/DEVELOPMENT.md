# Developing Lumina

A Kotlin Multiplatform app with one Compose UI for Android, desktop and iOS. It runs over a Rust core
(capture, encoding, transport, cryptography) that it calls through UniFFI. The Android app is
`:app:android` and the desktop app is `:app:desktop`.

[README](../README.md) · [Contributing](CONTRIBUTING.md) · [Architecture](ARCHITECTURE.md) ·
[Repository map](REPOSITORY_MAP.md) · [Omarchy host](omarchy-host.md) · [Releases](updates.md) ·
[Security](SECURITY.md)

## Quick start

```bash
git clone https://github.com/bernaferrari/lumina.git
cd lumina
MOBILE_SCOPE=android ./scripts/build-rust-mobile.sh release && ./gradlew :app:android:installDebug
```

## What you need

| Tool | Version | Notes |
| --- | --- | --- |
| JDK | 17 | Use the Gradle version selected by `./gradlew`. |
| Rust | stable | Tracked in `rust-toolchain.toml` (minimum 1.99). Android also needs `rustup target add aarch64-linux-android x86_64-linux-android` and `cargo install cargo-ndk --locked`. |
| Android SDK + NDK | compileSdk 37, minSdk 26 | Set `ANDROID_HOME`. The NDK is found in the SDK or through `ANDROID_NDK_HOME`. |
| Xcode, XcodeGen, CocoaPods | current | Only for iOS, on macOS. |
| Node | 26 | Only for web viewer tests, the website and Screenshot Studio. |

System libraries for Linux, macOS and Windows are listed in [Contributing](CONTRIBUTING.md#development-environment).

## Run it

| Target | Shares / connects | Command |
| --- | --- | --- |
| Android | both | `make android`, then `./gradlew :app:android:installDebug` |
| Desktop (macOS, Windows, Linux) | both | `SKIP_MOBILE=1 ./scripts/build-rust.sh debug`, then `./gradlew :app:desktop:run -Plumina.nativeProfile=debug --max-workers=2` |
| Desktop with Compose Hot Reload | both | `./gradlew :app:desktop:hotRunDesktop --auto --max-workers=2` (after the debug native build; see [Hot Reload](DESKTOP_HOT_RELOAD.md)) |
| iPhone and iPad | connects | `./scripts/build-ios-app.sh simulator` or `device` ([iOS guide](../app/ios/native/README.md)) |
| Browser viewer | connects | `./scripts/demo-web.sh` |
| Omarchy host, from a checkout | shares | `bash omarchy/install-source.sh --from-checkout` on the Omarchy computer ([setup guide](../omarchy/README.md)) |

Without `-Plumina.nativeProfile=debug`, the desktop app loads the release native build from
`./scripts/build-rust.sh release` (`make rust-release`). Other useful targets in the `Makefile`:

| Command | What it does |
| --- | --- |
| `make package-desktop` | Builds a desktop installer into `dist/` |
| `make relay` | Starts the local connection server and TURN stack (Docker) |
| `make rust-prune` | Reclaims Rust build space and keeps release artifacts |

## Where things live

| Path | What's there |
| --- | --- |
| `app/android`, `app/desktop`, `app/ios` | Platform entry points. The SwiftUI shell is in `app/ios/native`. |
| `app/web` | Browser viewer and extension |
| `shared/` | Kotlin Multiplatform domain, engine, network, connectivity, plugins and UI |
| `rust/` | Native engine, `lumina-ffi` (UniFFI), host agent and connection server |
| `host-agent/` | Kotlin wrapper around the Rust `lumina-host-agent` binary |
| `omarchy/` | Host installer, bar widget, menu and updater for Omarchy/Hyprland |
| `scripts/` | Native builds, bindings, packaging and check scripts |
| `deploy/` | Docker Compose for a self-hosted connection server |
| `store-listing/` | Google Play listing and Screenshot Studio |

## Before you push

```bash
make test        # what CI runs: script checks, web tests, Rust fmt/clippy/deny/test, ktlint, Kotlin suites
make desktop-test # desktop Kotlin suites with freshly built debug bindings
make handshake-interop # exercise Rust and browser peers in both directions
make fuzz-lock-check # verify the standalone parser fuzz workspace lockfile
make docs-check  # local Markdown links and doc contracts
# Android changes:
./gradlew :app:android:assembleDebug :app:android:lintDebug :app:android:testDebugUnitTest --max-workers=2
```

[`ci.yml`](../.github/workflows/ci.yml) runs these, plus the Android, iOS, macOS, Windows,
fuzzing, Miri and end-to-end jobs. `make test` needs current Android JNI libraries. `make smoke`
needs a running relay and is not part of CI. The full test matrix is in
[Contributing](CONTRIBUTING.md#tests).

## Store screenshots and icon

The store art is made with [Screenshot Studio](https://github.com/bernaferrari/screenshot-studio) (`npx screenshot-studio`).
The listing's files are described in [store-listing/README.md](../store-listing/README.md).

- The `storeCapture` build type (`app/android/src/storeCapture`, package `com.lumina.app.storecapture`)
  is the real app. On first start it seeds two fictional saved computers. It connects to a real
  Omarchy computer, where `store-listing/host/` lays out a fictional project, notes and web page.
  `theme.sh` switches to a light theme for two shots and always switches back.
- `LUMINA_HOST=<user@omarchy-host> LUMINA_ADDRESS=<ip:port> npx screenshot-studio recapture` runs
  `assembleStoreCapture`, installs the APK and captures every size on the capture emulator. That
  emulator is `CAPTURE_SERIAL` (default `emulator-5578`) and never a personal phone. The script then
  exports. Pass a locale (`en-US`) or `--profile phone`, `--no-build` or `--no-capture` to narrow
  the run. The scene tour is `store-listing/capture.tour.ts`.
- Export only: `npx screenshot-studio export --locale en-US`. Live editor: `npx screenshot-studio studio --open`.
- Icon: the layers are in `store-listing/brand/*.svg` and the targets (Android, web, extension,
  website) are in `brand/icon.json`. Regenerate them all with
  `npx screenshot-studio icons`.

Before capturing, dismiss the computer's notifications. Check every image for personal data before you keep it.

## Good to know

- **Native identity.** `liblumina_ffi.so` records the source revision, version and ABI it was built
  from. Cargo, Gradle, and the packaging scripts resolve the same stamp with
  `python3 scripts/native-source-identity.py .`. Builds with modified native
  inputs include a dirty fingerprint. The app refuses to connect when these differ from its Kotlin code. Every Android build
  runs `:app:android:verifyNativeIdentity` first and fails on a stale library. After you pull or
  commit, rebuild with `MOBILE_SCOPE=android ./scripts/build-rust-mobile.sh release`. For UI-only
  work, `-Plumina.android.allowStaleNative=true` turns the failure into a warning, but that build
  can't connect.
- **Rust changes need a restart.** Hot Reload only reloads Kotlin UI. After changing Rust, rebuild the
  debug native build and relaunch.
- **Rust dev builds** keep incremental compilation for local crates and omit DWARF in dev and test.
  For source locations in a local debug build, use `CARGO_PROFILE_DEV_DEBUG=line-tables-only`.
  To reclaim space while keeping dependency libraries and incremental caches, run
  `./scripts/prune-rust-target.sh old-tests`. This keeps the newest build of each test or example,
  any copy built in the last 48 hours, and executables linked to another output.
- **Signing.** Android release signing reads `lumina.android.signing.*` Gradle properties or
  `LUMINA_ANDROID_*` environment variables (see [`app/android/build.gradle.kts`](../app/android/build.gradle.kts)).
  Never commit keystores. Without one, the release APK is unsigned, unless
  `-Plumina.android.signing.debugFallback=true` asks for debug signing to install an R8 build locally.
- **Generated outputs stay out of Git.** Native libraries, bindings and packages are build outputs.
  `scripts/check-source-artifacts.sh` (part of `make test`) rejects them.
- **Releases.** See [Release updates](updates.md) and the [release checklist](RELEASE_CHECKLIST.md).
  Platform scope is in [Distribution](DISTRIBUTION.md).
