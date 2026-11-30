# Repository map

This is the short contributor/operator map for the checked-in repository. It is
derived from `settings.gradle.kts`, `rust/Cargo.toml`, the compose files, and
the scripts named below. Run `./scripts/check-docs.sh` after changing one of
those contracts. The commands here establish local source/build behavior only;
they do not establish CI, physical-device, off-site-network, signing,
notarization, store, or packaged-iOS validation.

If a local command cannot establish a claim, record the result as `unknown` or
`unsupported`; do not infer release status from a source build or fixture.

## Source and module boundaries

### Kotlin/Compose build

`settings.gradle.kts` is the authoritative Gradle module list:

| Gradle module | Source directory | Boundary |
|---|---|---|
| `:shared:domain` | `shared/domain` | Config, models, persistence, credential custody, and policy |
| `:shared:engine` | `shared/engine` | Session engines and the Kotlin↔Rust UniFFI bridge |
| `:shared:connectivity` | `shared/connectivity` | Discovery, endpoint selection, relay, pairing, and transport policy |
| `:shared:network` | `shared/network` | Shared connection/socket helpers |
| `:shared:plugins` | `shared/plugins` | Optional session plugins |
| `:shared:ui` | `shared/ui` | Compose screens, navigation, and ViewModels |
| `:shared:eventlog` | `app/eventlog` | Shared event logging; the non-standard `projectDir` is intentional |
| `:app:desktop` | `app/desktop` | JVM desktop viewer/host entry point and installer tasks |
| `:app:android` | `app/android` | Android viewer/host entry point and APK tasks |
| `:app:ios` | `app/ios` | iOS Compose framework entry point; not an app shell |
| `:host-agent` | `host-agent` | Kotlin launcher for the Rust host agent |

`app/web` is not a Gradle module. It is a static browser viewer served by the
Rust relay or the local `scripts/demo-web.sh` path. `app/web/extension` is a
Chrome Manifest V3 source tree, not a published Chrome Web Store artifact.

### Rust workspace

The root `rust/Cargo.toml` owns all 16 workspace packages. `default-members`
is the shipping product set, so a bare `cargo build` or `cargo test` in `rust/`
builds only those. CI checks every package with `--workspace`.

| Status | Packages |
|---|---|
| Product (default members) | Core/bridge: `lumina-core`, `lumina-crypto`, `lumina-ffi`. Capture/media: `lumina-capture`, `lumina-encode`, `lumina-decode`. Transport/protocols: `lumina-transport`, `lumina-discovery`, `lumina-vnc`, `lumina-rdp`, `lumina-sunshine`. Processes: `lumina-host-agent`, `lumina-relay` |
| Optional (browser viewer) | `lumina-web-gateway`, `lumina-vnc-gateway`; build or run them with `-p` (for example `cargo run -p lumina-web-gateway`) |
| Experimental | `lumina-moq`: Media over QUIC. It is linked into `lumina-ffi` and `lumina-host-agent`, but viewers offer the MoQ transport only in developer mode and the host publishes only with an explicit `--moq-relay` |

Keep UI intent in `shared/ui`, connection policy in `shared/connectivity`,
session/native orchestration in `shared/engine`, and protocol/media mechanics
in the relevant Rust crate. Changes to an exported `lumina-ffi` surface also
require the generated Kotlin/Swift binding path described in
[`CONTRIBUTING.md`](CONTRIBUTING.md#uniffi-bindings).

## Build and check map

| Goal | Repository command | Local result |
|---|---|---|
| Rust workspace and desktop UniFFI | `./scripts/build-rust.sh` | Rust build; generated Kotlin bindings when the selected profile produces the FFI library |
| Android JNI + iOS native inputs | `MOBILE_SCOPE=android ./scripts/build-rust-mobile.sh` or `MOBILE_SCOPE=ios ./scripts/build-rust-mobile.sh` | Native libraries/XCFramework and bindings for the selected toolchain; not an app or device result |
| Desktop run | `./gradlew :app:desktop:run --no-daemon` | Local Compose Desktop process |
| Android debug APK | `./gradlew :app:android:assembleDebug --no-daemon` | Local APK build; use `scripts/check-android-apk.sh` after assembly |
| Web unit tests | `make web-check` | TypeScript checking plus Node contract tests without a browser or remote service; requires locked website dependencies (`cd website && pnpm install --frozen-lockfile`) |
| Documentation contract | `./scripts/check-docs.sh` or `make docs-check` | Local file/link/fence/module/extension contract checks |
| Hermetic script gate | `python3 scripts/test-workflows.py` | Installer, packaging, release-metadata, docs and resource fixtures; no network, device or compiled Lumina artifact |
| Broad local gate | `make test` or `./scripts/ship.sh` | Configured local Rust/Kotlin/web checks only |

The release-oriented local evidence helpers are intentionally separate:
`./scripts/release-metadata.sh --check`, `./scripts/test-release-metadata.sh`,
`./scripts/test-artifact-identity.sh`, `python3 scripts/test-support-bundle.py`,
and `python3 scripts/test-setup-omarchy.py`. They inspect source contracts or
fixtures; they do not turn local output into release evidence.
`python3 scripts/check-release-version.py` is the tag-driven release version
gate used by the release workflow (its fixture test is
`scripts/test-check-release-version.py`). `scripts/prepare-macos-updater.py` is
not run directly: the desktop Gradle build calls it to embed and seal Sparkle
after `createDistributable` on macOS.

## Script checks

`scripts/test-workflows.py` selects the hermetic checks: every Python fixture
test it lists, `test-omarchy-service.mjs`, `check-docs.sh`,
`test-release-metadata.sh`, `test-artifact-identity.sh`,
`test-check-release-version.py` and `test-desktop-invitation-process.py`
(compiles with `kotlinc`), plus `test-macos-dmg-contents.py` and
`test-native-decoder-resize.sh` (VideoToolbox) on macOS. A missing tool is a
local skip but a failure when `CI` is set.

These checks need a build product, so they run in the CI job that builds it:

| Check | Needs | Where |
|---|---|---|
| `scripts/check-android-jni.sh`, `scripts/test-android-jni-artifact.py`, `scripts/check-android-apk.sh` | Current Android JNI libraries and bindings, APKs | Android job |
| `scripts/test-ios-host-encoder.sh`, `scripts/test-ios-received-file-errors.sh` | Host debug `lumina-ffi` dylib and `uniffi-bindgen`, Xcode | macOS Rust job |
| `scripts/test-native-presentation.sh`, `scripts/test-rust-memory.sh` | Xcode clang / nightly Miri | macOS Rust and Miri jobs |
| `scripts/check-ios-artifact.sh`, `scripts/build-ios-app.sh` | iOS XCFramework and Kotlin framework | iOS Kotlin job |
| `scripts/test-security-inputs.sh` | Rust workspace native dependencies | Rust job |
| `scripts/test-ios-shell.sh` | Xcode, XcodeGen and an iOS Simulator (no Kotlin or Rust build) | iOS shell job |
| `scripts/package-desktop.sh` then `scripts/test-macos-dmg-contents.py --app … --dmg … --expect-adhoc` | Release Rust build, JDK 21 jpackage; no signing secrets | macOS package dry-run job |
| `cargo hack check --each-feature` (no script) | Linux capture/codec/VA-API development packages | Rust feature matrix job |

### Device and acceptance-gate checks

These need hardware, a GUI session, a running relay/host or the network. They
are acceptance-gate tools for [the release checklist](RELEASE_CHECKLIST.md),
not CI checks; a skipped run stays `unknown`.

| Script | Requires |
|---|---|
| `scripts/test-awt-presentation.sh` | macOS GUI session, packaged desktop app image and matching native library |
| `scripts/crd-smoke-automated.sh` (`make smoke`), `scripts/crd-smoke-record-api.sh` | A running local relay (`make relay`) |
| `scripts/moq-smoke.sh`, `scripts/start-moq-relay.sh`, `scripts/crd-smoke-record-moq.sh` | Docker MoQT relay, LAN host and a manual viewer step |
| `scripts/wan-soak.sh`, `scripts/wan-turn-smoke.sh`, `scripts/verify-turn.sh` | A running relay with TURN configured; off-site network for WAN claims |
| `scripts/gateway-fs-smoke.sh` | Locally built host and gateway processes on loopback ports |
| `scripts/latency-bakeoff.sh`, `scripts/reconnect-soak.sh`, `scripts/codec-readiness.sh`, `scripts/pipeline-latency.sh`, `scripts/quality-9.sh` | Release Rust builds; results describe only the measuring machine and its encoders |
| `scripts/diagnose-omarchy-host.sh` | An installed Omarchy host and its network |

## Operator and deployment map

| Path | Components and ports | Entry point and boundary |
|---|---|---|
| Local compose relay | `lumina-relay` plain HTTP `127.0.0.1:8080` (explicit `RELAY_INSECURE_HTTP=1`), QUIC `:4433`; `coturn`; optional `moq-relay` `:4443` | `docker compose -f deploy/compose.yml up --build`; development only. Outside this file the relay refuses plain HTTP on non-loopback binds unless TLS or `--insecure-http` is configured |
| Local web demo | Host QUIC `:4433`, gateway WebSocket `:8090`, static viewer `:8080` | `./scripts/demo-web.sh`; optional browser viewer, bound to loopback by default, stopped with `Ctrl-C` |
| Omarchy/Hyprland host | Rust `lumina-host-agent` as a systemd user service; bar, menu and firewall integration; logged-in graphical session | `omarchy/install.sh` (see [`omarchy/README.md`](../omarchy/README.md)); from a checkout, `./scripts/setup-omarchy.sh --dry-run` previews the per-user host install. Details in [`docs/omarchy-host.md`](omarchy-host.md); no pre-login/unattended guarantee |
| Desktop package | Current-OS installer plus `dist/lumina-host-bundle-*` | `./scripts/package-desktop.sh`; local unsigned artifacts and identity metadata |
| Production-shaped relay config | TLS relay, coturn, persistent SQLite volume, `RELAY_STATE_KEY` | `./scripts/onboard-relay-prod.sh`; configuration workflow only, not off-site acceptance |

Keep `deploy/relay/prod.env` and TLS keys out of version control. For the
operator-facing sequence and secret handling, use
[`docs/DISTRIBUTION.md`](DISTRIBUTION.md). For host prerequisites and the
`--doctor` diagnostic, use [`docs/omarchy-host.md`](omarchy-host.md).

## Chrome extension contract

The source extension contract is deliberately small and can be checked without
Chrome:

- `app/web/extension/manifest.json` is Manifest V3. Its action opens
  `popup.html`, declares `background.js` as a module service worker, requests
  `storage`, and allows `http://*/*` plus `https://*/*` viewer destinations.
- `popup.js` owns the current connect flow. It reads and writes the
  `chrome.storage.sync` keys `host` and `viewerUrl`. Both start empty; first use
  opens viewer setup and requires an explicitly configured HTTP(S) viewer URL.
- The shared `connection.js` validates a nonempty host and an HTTP(S) URL without
  embedded credentials. A connect target preserves existing URL parameters with
  `host=<value>&connect=1` query parameters added. The popup opens it with
  `chrome.tabs.create`; the web viewer resolves those parameters in
  `app/web/src/connect.js`.
- `background.js` contains the equivalent `connect` message handler for future
  callers, but the popup currently opens its tab directly. Do not document the
  service worker as a required runtime API until a caller uses that message
  path.

Regenerate icons with `python3 scripts/generate-web-icons.py` when icon inputs
change. Loading the directory unpacked in Chrome is a local development check;
the repository does not claim a store upload, review, signing, or published
extension.
