# Contributing to LuminaFlex

LuminaFlex is Kotlin Multiplatform + Compose over a Rust core. This gets you
from clone to a local build; it does not make CI, physical-device, off-site,
packaged-iOS, or signed-release claims. See the
[contributor/operator guide](docs/CONTRIBUTOR_OPERATOR_GUIDE.md) for the
evidence boundaries and operator workflow.

Use the [repository map](docs/REPOSITORY_MAP.md) when deciding which module,
script, relay path, or browser extension contract a change belongs to.

## Development environment

| Tool | Version | Notes |
|------|---------|-------|
| **JDK** | 17 | Temurin recommended |
| **Gradle** | 9.6.1 (wrapper) + AGP 9.2.1 | always use `./gradlew`, never a system Gradle |
| **Rust** | 1.96 (pinned) | Installed automatically from `rust-toolchain.toml`; install `cargo-deny` for the full gate |
| **Android SDK + NDK** | minSdk 26 | set `ANDROID_HOME`; `cargo install cargo-ndk` for mobile |
| **Xcode** | current | iOS + macOS hardware paths (macOS only) |

### Linux

```bash
# System deps (capture/encode libs) — install once
sudo apt-get install -y libpipewire-0.3-dev libvpx-dev libopus-dev libdav1d-dev \
  libssl-dev libxcb1-dev libwayland-dev pkg-config nasm yasm
```

### macOS

```bash
# Mirrors the CI macos-rust job (.github/workflows/ci.yml)
brew install dav1d libvpx opus pkg-config
```

### Windows

- Visual Studio Build Tools with the **C++ workload** for the
  `x86_64-pc-windows-msvc` target (DXGI / Media Foundation headers).
- CI's windows-rust job runs on `windows-latest` and checks: (1)
  `cargo check -p lumina-encode --no-default-features --features windows-mf`,
  (2) a full-workspace `cargo check`, (3) `cargo check -p lumina-host-agent
  --features windows-hw`, and (4) `cargo clippy --workspace -- -D warnings`.
  GitHub runners pre-install MSVC, so a local full-workspace build may surface
  additional requirements (e.g. OpenSSL for `openssl-sys`) — follow the
  `cargo build` output if a crate complains about missing native deps.

## Get the code

```bash
git clone https://github.com/bernaferrari/luminaflex && cd luminaflex
./scripts/build-rust.sh     # Rust core + UniFFI Kotlin bindings
./gradlew :app:desktop:run  # launch the desktop viewer
```

## Build per platform

```bash
./gradlew :app:desktop:packageDmg          # desktop installer (Msi / Deb too)
./scripts/build-rust-mobile.sh             # Android JNI + iOS XCFramework + Swift bindings
./gradlew :app:android:assembleDebug       # Android APK
docker compose up --build                  # relay (HTTP :8080 · QUIC :4433)
./scripts/demo-web.sh                      # web viewer → http://127.0.0.1:8080
```

### iOS (viewer framework — no in-repo app shell)

The repo ships **no Xcode project or Podfile**, so iOS cannot be launched from
source alone; you integrate the produced frameworks into your own Xcode app.
Two parallel artifacts exist:

1. **`LuminaFlex` static framework** (`:app:ios`) — a Compose UI shell factory
   only (`MainViewController()`); CI links it but nothing runs it.
2. **The CocoaPods pair** (the intended Xcode consumption path):
   [`shared/engine/lumina-ffi-ios/LuminaFfi.podspec`](shared/engine/lumina-ffi-ios/LuminaFfi.podspec)
   (Rust XCFramework + Swift media views such as `LuminaGpuVideoView`) and
   [`shared/engine/LuminaEngine.podspec`](shared/engine/LuminaEngine.podspec)
   (Kotlin engine framework via a `syncFramework` script phase; depends on `LuminaFfi`).

```bash
# 1. Rust XCFramework + Swift bindings → shared/engine/lumina-ffi-ios/Sources
./scripts/build-rust-mobile.sh

# 2. Required before the first `pod install` (the podspec's syncFramework
#    phase needs a framework to exist)
./gradlew :shared:engine:generateDummyFramework

# 3. In your Xcode app's Podfile, reference both local pods:
#    pod 'LuminaFfi', :path => '../shared/engine/lumina-ffi-ios'
#    pod 'LuminaEngine', :path => '../shared/engine'
pod install
```

Then open the `.xcworkspace`, and:

- **Simulator:** pick an iOS simulator destination and Run
  (`xcrun simctl list devices available` to list them).
- **Device:** select your device, set a signing team, and Run.

In Swift, host the Compose UI with `MainViewController()` from the Kotlin
framework, or embed the `LuminaGpuVideoView` media views directly. These last
steps describe the intended flow from the podspecs; they are not exercised by
any in-repo harness (CI only runs `:app:ios:linkDebugFrameworkIosSimulatorArm64`),
so treat them as guidance rather than verified instructions.

## UniFFI bindings

`lumina-ffi` is the Rust↔Kotlin bridge — keep `lib.rs` a thin index (logic lives in the right `lumina-*` crate or Kotlin `shared` module). Regenerate after changing any `#[uniffi::export]` surface:

```bash
./scripts/bindgen-kotlin.sh    # → shared/engine/generated/uniffi  (debug dylib)
./scripts/build-rust-mobile.sh # also emits Swift bindings + the iOS XCFramework
```

## Tests

```bash
# Rust (unit + integration)
cd rust && cargo test --workspace

# Kotlin (desktopTest suites — same set as CI / `make test`)
./gradlew :app:desktop:desktopTest :shared:domain:desktopTest :shared:connectivity:desktopTest \
  :shared:engine:desktopTest :shared:network:desktopTest \
  :shared:eventlog:desktopTest :shared:ui:desktopTest :shared:plugins:desktopTest \
  :shared:domain:testAndroidHostTest :shared:connectivity:testAndroidHostTest \
  :shared:engine:testAndroidHostTest :shared:network:testAndroidHostTest \
  :shared:eventlog:testAndroidHostTest :shared:ui:testAndroidHostTest \
  :shared:plugins:testAndroidHostTest

# Web viewer (plain Node — no framework)
for f in app/web/test/*.test.mjs; do node "$f"; done

make test     # full local gate (Rust workspace + Kotlin desktopTest modules above)
make docs-check # local Markdown/link/module/extension contract check
make rust-prune       # reclaim Rust debug/mobile build artifacts; keeps release output
make rust-prune-light # remove only incremental and dSYM caches

# Validate the committed Android JNI artifacts before packaging
./scripts/check-android-jni.sh

# After assembling, verify the APK contains the Lumina and JNA runtimes
./scripts/check-android-apk.sh
```

## Code style

| Surface | Tool | Command |
|---------|------|---------|
| Rust | `rustfmt` + clippy `-D warnings` | `cargo fmt --all -- --check && cargo clippy --workspace -- -D warnings` |
| Kotlin | `ktlint` (`kotlin.code.style=official`) | `./gradlew ktlintCheck` |
| Web JS | 2-space, plain Node tests | Prettier recommended, not yet enforced |

## Pull requests

1. Branch from `main`; keep PRs focused — one concern each.
2. Imperative title; link the issue in the body.
3. Treat CI as a separate maintainer/review gate: it may run Rust
   build/clippy/test, Kotlin desktop tests + Android assemble, web tests, relay
   smoke, and cargo-deny. A local pass is not a CI result, and a missing or
   failed CI job must remain visible rather than being converted into a local
   release claim. Transitive advisories that cannot be bumped are listed with
   reasons in `deny.toml`.
4. Local pre-flight: `./scripts/ship.sh` (web + clippy + tests). The script
   never commits or pushes unless `--publish` is explicitly supplied; do not
   use `--publish` for a review-only change.

Read [ARCHITECTURE.md](ARCHITECTURE.md) for design context and [docs/SECURITY.md](docs/SECURITY.md) before touching crypto or relay code.
