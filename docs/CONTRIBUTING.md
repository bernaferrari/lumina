# Contributing to Lumina

Lumina is Kotlin Multiplatform + Compose over a Rust core. This gets you
from clone to a local build; it does not make CI, physical-device, off-site,
packaged-iOS, or signed-release claims. See the
[contributor/operator guide](CONTRIBUTOR_OPERATOR_GUIDE.md) for the
evidence boundaries and operator workflow.

Use the [repository map](REPOSITORY_MAP.md) when deciding which module,
script, relay path, or browser extension contract a change belongs to.

## Development environment

| Tool | Version | Notes |
|------|---------|-------|
| **JDK** | 17 | Temurin recommended |
| **Gradle** | 9.8.1 (wrapper) + AGP 9.4.1 | always use `./gradlew`, never a system Gradle |
| **Rust** | stable | Installed automatically from `rust-toolchain.toml` (minimum 1.99); install `cargo-deny` for the full gate |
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
git clone https://github.com/bernaferrari/lumina && cd lumina
./scripts/build-rust.sh     # Rust core + UniFFI Kotlin bindings
./gradlew :app:desktop:run  # launch the desktop viewer
```

## Build per platform

```bash
./gradlew :app:desktop:packageDmg          # desktop installer (Msi / Deb too)
./scripts/build-rust-mobile.sh             # Android JNI + iOS XCFramework + Swift bindings
./gradlew :app:android:assembleDebug       # Android APK
docker compose -f deploy/compose.yml up --build  # relay (HTTP :8080 · QUIC :4433)
./scripts/demo-web.sh                      # web viewer → open the URL the gateway prints
```

### iOS application

The in-repository SwiftUI shell embeds the shared Compose app. XcodeGen generates
its Xcode project; the project and native binaries are ignored rather than stored
as source. Use the [iOS application guide](../app/ios/native/README.md).

With Xcode, CocoaPods, XcodeGen and Rust iOS targets available:

```bash
MOBILE_SCOPE=ios ./scripts/build-rust-mobile.sh debug
./scripts/build-ios-app.sh simulator
# Or an unsigned arm64 device build:
./scripts/build-ios-app.sh device
```

The build script checks native freshness, builds the shared framework, stages
matching platform frameworks and builds the generated shell. To run on an iPhone
or iPad, open the generated `app/ios/native/LuminaIOS.xcodeproj` in Xcode and select
your development team. Keep signing credentials outside the repository.

CI is configured to link the shared framework, build the unsigned simulator app
and run shared simulator tests. A configured job is not evidence it executed:
check the candidate run's actual outcome. Local compilation does not establish
physical-device acceptance or App Store distribution.

The local CocoaPods specifications remain available for framework integration:
[`LuminaFfi.podspec`](../shared/engine/lumina-ffi-ios/LuminaFfi.podspec) and
[`LuminaEngine.podspec`](../shared/engine/LuminaEngine.podspec). Building a separate
app around those frameworks is optional; it is not necessary to launch the
repository's iOS shell.

## UniFFI bindings

`lumina-ffi` is the Rust↔Kotlin bridge — keep `lib.rs` a thin index (logic lives in the right `lumina-*` crate or Kotlin `shared` module). Regenerate after changing any `#[uniffi::export]` surface:

```bash
./scripts/bindgen-kotlin.sh    # → shared/engine/generated/uniffi/desktop  (debug dylib; Android: build-rust-mobile.sh → …/android)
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

### End-to-end session loop

`rust/lumina-host-agent/tests/e2e_session_loop.rs` runs the whole session on one
machine, with no display or input devices: it pairs through
`lumina-host-agent --export-pairing`, starts the real host binary, connects the
real native viewer engine (`lumina-ffi`, the API the Kotlin apps call), checks that
decoded AV1 frames carry the host's picture, sends pointer, keyboard, scroll and
text input and checks that the host received exactly those events, then
disconnects. It runs this twice against a host that admits one viewer, so a slot
that disconnect fails to release breaks the second run.

Two test-only seams stand in for a desktop. Both exist only with the
`e2e-test-hooks` feature, which no shipping build enables:
`--source test-pattern` streams synthetic frames
(`lumina_capture::TestPatternBackend`), and `--test-input-log PATH` records
injected input as JSON lines instead of sending it to the OS.

```bash
cd rust
cargo test -p lumina-host-agent --features e2e-test-hooks --test e2e_session_loop
```

CI runs it in the `e2e` job. Real-desktop coverage (Hyprland capture, uinput,
pixels changing in response to input) stays in the opt-in
`NativeVisualInputAcceptanceTest` (`shared/engine/src/desktopTest`), which needs
`LUMINA_ACCEPTANCE_*` to point at a disposable Linux host.

### Fuzzing

`rust/fuzz` holds [cargo-fuzz](https://github.com/rust-fuzz/cargo-fuzz) targets for
every parser of bytes a peer, relay client or VNC server controls. It is its own
Cargo workspace, so product builds never compile it. It needs a nightly toolchain
and `cargo install cargo-fuzz`; CI's `fuzz` job runs each target for 40 seconds.

```bash
cd rust
cargo +nightly fuzz list
cargo +nightly fuzz run -a control-message -- -max_total_time=60
# Reproduce or shrink a finding written to fuzz/artifacts/<target>/
cargo +nightly fuzz run -a control-message fuzz/artifacts/control-message/crash-<hash>
cargo +nightly fuzz tmin -a control-message fuzz/artifacts/control-message/crash-<hash>
```

Always pass `-a` (debug assertions): integer overflow becomes a finding, and the
relay's password hashing stays cheap. Small hand-made seeds live in
`fuzz/corpus/<target>/seed-*`; the fuzzer adds further inputs there, which Git
ignores. Fix each crash in the owning crate and add a regression unit test there.

| Target | Untrusted input |
|--------|-----------------|
| `control-message` | `LMNC` control frames, the post-AEAD record decode with bounded inflate, every typed payload parser |
| `e2ee-record` | AEAD records under a fixed key (a modified record must never open), encrypted video packets, handshake frames |
| `video-packet` | `LMN1` video headers and `LMF1` WebRTC fragment reassembly |
| `video-datagram` | `LVF1` datagram geometry, Reed-Solomon repair and expiry (lossy round trips must repair exactly) |
| `access-request` | Ask to connect commit/reveal (kinds 58-60) and decisions; honest exchanges must agree on the code |
| `companion-request` | Companion requests, control-lease payloads, icon addresses and responses |
| `input-wire` | `MSG_INPUT` JSON against `lumina_core::input_wire` and the host shape check |
| `file-transfer` | Transfer start/chunk/list/download payloads; created names stay one path component, resolved paths stay in home |
| `relay-request` | Request sequences through the relay router, plus its base32/TOTP, proxy CIDR and header parsers |
| `vnc-rfb` | A hostile RFB server: banner, security types (VNC, ARD), ServerInit and every server message |
| `vnc-gateway` | The VNC gateway's browser connect/authenticate JSON and Origin, the destination's RFB banner, and the SSRF address classification (IPv4-mapped and NAT64 forms judged by their IPv4 address) |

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

Read [ARCHITECTURE.md](ARCHITECTURE.md) for design context and [docs/SECURITY.md](SECURITY.md) before touching crypto or relay code.
