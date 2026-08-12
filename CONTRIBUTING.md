# Contributing to LuminaFlex

LuminaFlex is Kotlin Multiplatform + Compose over a Rust core. This gets you from clone to a passing build.

## Development environment

| Tool | Version | Notes |
|------|---------|-------|
| **JDK** | 17 | Temurin recommended |
| **Gradle** | 9.6.1 (wrapper) + AGP 9.2.1 | always use `./gradlew`, never a system Gradle |
| **Rust** | 1.96 (pinned) | Installed automatically from `rust-toolchain.toml`; install `cargo-deny` for the full gate |
| **Android SDK + NDK** | minSdk 26 | set `ANDROID_HOME`; `cargo install cargo-ndk` for mobile |
| **Xcode** | current | iOS + macOS hardware paths (macOS only) |

```bash
# Linux system deps (capture/encode libs) — install once
sudo apt-get install -y libpipewire-0.3-dev libvpx-dev libopus-dev libdav1d-dev \
  libssl-dev libxcb1-dev libwayland-dev pkg-config nasm yasm
```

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
3. CI must pass: Rust build/clippy/test, Kotlin desktop tests + Android assemble, web tests, relay smoke, cargo-deny (advisories/bans/licenses). Transitive advisories that cannot be bumped are listed with reasons in `deny.toml`.
4. Local pre-flight: `./scripts/ship.sh` (web + clippy + tests). **Don't run `ship.sh --publish` in a PR** — CI is the gate.

Read [ARCHITECTURE.md](ARCHITECTURE.md) for design context and [docs/SECURITY.md](docs/SECURITY.md) before touching crypto or relay code.
