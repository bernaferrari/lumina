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

The root `rust/Cargo.toml` owns all 17 workspace packages. The package groups
are:

- Core/bridge: `lumina-core`, `lumina-crypto`, `lumina-ffi`.
- Capture/media: `lumina-capture`, `lumina-encode`, `lumina-decode`.
- Transport/protocols: `lumina-transport`, `lumina-discovery`, `lumina-moq`,
  `lumina-vnc`, `lumina-rdp`, `lumina-sunshine`.
- Processes and adapters: `lumina-host-agent`, `lumina-viewer`,
  `lumina-relay`, `lumina-web-gateway`, `lumina-vnc-gateway`.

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
| Web unit tests | `for f in app/web/test/*.test.mjs; do node "$f"; done` | Node contract tests without a browser or remote service |
| Documentation contract | `./scripts/check-docs.sh` or `make docs-check` | Local file/link/fence/module/extension contract checks |
| Broad local gate | `make test` or `./scripts/ship.sh` | Configured local Rust/Kotlin/web checks only |

The release-oriented local evidence helpers are intentionally separate:
`./scripts/release-metadata.sh --check`, `./scripts/test-release-metadata.sh`,
`./scripts/test-artifact-identity.sh`, `python3 scripts/test-support-bundle.py`,
and `python3 scripts/test-setup-omarchy.py`. They inspect source contracts or
fixtures; they do not turn local output into release evidence.

## Operator and deployment map

| Path | Components and ports | Entry point and boundary |
|---|---|---|
| Local compose relay | `lumina-relay` plain HTTP `127.0.0.1:8080` (explicit `RELAY_INSECURE_HTTP=1`), QUIC `:4433`; `coturn`; optional `moq-relay` `:4443` | `docker compose -f deploy/compose.yml up --build`; development only. Outside this file the relay refuses plain HTTP on non-loopback binds unless TLS or `--insecure-http` is configured |
| Local web demo | Host QUIC `:4433`, gateway WebSocket `:8090`, static viewer `:8080` | `./scripts/demo-web.sh`; local LAN demo, stopped with `Ctrl-C` |
| Omarchy/Hyprland host | Rust `lumina-host-agent`; optional gateway; logged-in graphical session | `./scripts/setup-omarchy.sh --dry-run`, then [`docs/omarchy-host.md`](omarchy-host.md); no pre-login/unattended guarantee |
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
