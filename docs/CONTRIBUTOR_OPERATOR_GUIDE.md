# Contributor and operator guide

This repository is an engineering beta. Source implementations, local tests,
simulator observations, and release support are separate claims; the current
status of platform claims is recorded in
[`CAPABILITY_EVIDENCE.json`](CAPABILITY_EVIDENCE.json).

This guide describes reproducible local work only. It intentionally does not
claim a green CI run, a physical-device result, an off-site or DERP/WAN result,
an installable/signed iOS application, or a signed/notarized distribution.
Record unavailable evidence as `unknown` or `unsupported` instead of inferring
it from a build, a simulator, or a same-LAN exercise.

## Reproducible local setup

Use the checked-in toolchain and wrappers:

```bash
./gradlew --version       # JDK 17 and the checked-in Gradle wrapper
rustc --version           # Rust version from rust-toolchain.toml
bd prime                  # repository issue-tracking workflow
```

Build the native desktop library and generated Kotlin bindings with
`./scripts/build-rust.sh`. Build mobile JNI, the iOS XCFramework, and Swift
bindings with `./scripts/build-rust-mobile.sh`; an iOS framework build is not
an app-shell or physical-device acceptance result. When only one mobile
toolchain is available, use `MOBILE_SCOPE=ios` or `MOBILE_SCOPE=android` to
avoid coupling that artifact rebuild to the other platform's SDK; the default
`MOBILE_SCOPE=all` remains the complete mobile build.

For a focused change, prefer the smallest relevant gate:

```bash
cargo test --manifest-path rust/Cargo.toml -p lumina-core --lib
cargo test --manifest-path rust/Cargo.toml -p lumina-host-agent --all-targets
./gradlew :shared:connectivity:desktopTest :shared:engine:desktopTest :shared:ui:desktopTest --no-daemon
```

Run `make test` before a broad merge. Do not turn a missing platform toolchain,
failed CI job, or unavailable physical device into a passing evidence record.

### Small local evidence ladder

From a clean checkout, these checks exercise the repository's local contracts
without requiring private files or a remote service:

```bash
git status --short
./scripts/check-docs.sh
./scripts/release-metadata.sh --check
./scripts/test-release-metadata.sh
./scripts/test-artifact-identity.sh
python3 scripts/test-support-bundle.py
python3 scripts/test-setup-omarchy.py
./scripts/test-security-inputs.sh
```

`python3 scripts/test-workflows.py` runs the fixture checks above (all except
`release-metadata.sh --check` and `test-security-inputs.sh`, which compiles Rust)
together with the installer and packaging fixtures; see [the repository map](REPOSITORY_MAP.md#script-checks).
The broader local gate is `make test` (or `./scripts/ship.sh` when the full
Rust/Kotlin/web pre-flight is desired). Those commands test the checkout and
its available local toolchains; they do not validate CI, physical devices,
off-site networks, packaged iOS, signing, notarization, or store delivery.

Use the following meanings when reporting results:

| Local action | It establishes | It does not establish |
|---|---|---|
| `check-docs.sh` | required local docs, Markdown links/fences, the module map, and the checked-in extension contract agree | that a browser, Chrome Web Store package, CI job, or deployed operator path ran |
| `release-metadata.sh --check` | Gradle, Rust, Android, iOS podspec, and web-extension version sources agree | that anything built, tested, signed, or shipped |
| `test-release-metadata.sh` | the version-drift fixture and deterministic JSON contract pass | that the current platform can package or run |
| `test-artifact-identity.sh` | the hash/identity collector handles its fixture safely | that an artifact was built, tested, trusted, or signed |
| `test-support-bundle.py` | the diagnostics allowlist and rejection path pass | that the captured product runtime is healthy |
| `test-setup-omarchy.py` | installer quoting, metadata, reinstall, and deliberate trust-retention/deletion semantics pass in a fake user environment | that a real systemd session, signed binary, or unattended host lifecycle works |
| `test-security-inputs.sh` | bounded parser, media-auth, lease, input-cleanup, and stale-session suites pass locally | interoperability, fuzz coverage, CI, or runtime/network security acceptance |
| `make test` / `ship.sh` | the configured local correctness gates pass | CI status or runtime equivalence on other platforms |

Do not attach generated `build/`, `dist/`, credentials, pairing files, or
runtime configuration to an issue unless the report explicitly requires it and
the sensitive fields have been removed.

## Module and extension boundaries

The short source/build/deployment map is in
[`docs/REPOSITORY_MAP.md`](REPOSITORY_MAP.md). Keep it aligned with
`settings.gradle.kts`, `rust/Cargo.toml`, the compose ports, and the scripts it
names; `./scripts/check-docs.sh` verifies those local contracts.

- `shared/domain` owns persisted models, configuration, and credential storage.
- `shared/connectivity` owns endpoint selection, discovery, pairing, and relay
  workflows; identity pins must remain separate from route selection.
- `shared/engine` owns session orchestration and capability negotiation.
- `shared/ui` owns presentation state and user intent, not host authorization.
- `rust/lumina-ffi` is the narrow native bridge; session, callback, credential,
  and presentation state must be owned by an explicit session lease.
- `rust/lumina-host-agent` is the logged-in Hyprland companion. Host actions
  must use typed permissions, live capability checks, target identity, and a
  desktop generation/revision token.
- `rust/lumina-sunshine` is the bounded Sunshine protocol backend. It returns
  encoded media to platform adapters; it does not silently claim playback or
  mandatory media encryption when those paths are unavailable.

The browser extension is a separate source surface: `app/web/extension` is
Manifest V3, stores only `host` and `viewerUrl` through `chrome.storage.sync`,
and opens the web viewer with `?host=...&connect=1`. The popup currently calls
`chrome.tabs.create` directly; `background.js` exposes the matching message
handler for future callers, not a currently required runtime path. See the
[extension contract](REPOSITORY_MAP.md#chrome-extension-contract) before
changing either side of that URL/storage boundary.

New remote actions should be typed, correlated, bounded, and retry-safe. Do not
expose raw compositor IPC, replay toggles blindly after reconnect, or treat a
successful helper test as proof of a rendered interactive session.

## Omarchy host operation

The supported first host path is a logged-in Omarchy/Hyprland session. Preview
the installer before changing a machine:

```bash
./scripts/setup-omarchy.sh --dry-run
```

The installer uses a per-user systemd service, atomically replaces the host
binary, preserves the host identity directory, imports the graphical-session
environment, and restarts the service. It does not grant pre-login or
unattended secure-desktop access. Run the host agent's `--doctor` diagnostics
when capture, virtual input, or session environment is unavailable.

For a deliberate source checkout deployment, use the host guide in
[`docs/omarchy-host.md`](omarchy-host.md). Do not weaken firewall, compositor,
or input policy automatically to make setup appear successful.

For a local operator smoke path, keep the development relay on its documented
local ports and bring it up only for the duration of the exercise:

```bash
docker compose -f deploy/compose.yml up --build
# run the host/viewer exercise from docs/omarchy-host.md or the app
docker compose -f deploy/compose.yml down
```

The compose stack is development infrastructure, not a hosted or off-site
relay deployment. Before operating a real relay, use
[`DISTRIBUTION.md`](DISTRIBUTION.md), review TLS and TURN settings, keep
`RELAY_STATE_KEY` in a secret manager outside the data volume, and make a
backup/rotation plan. The repository does not claim that a public relay or
cross-network route has been accepted.

## Diagnostics and privacy

Generate the allowlist-only support archive with:

```bash
./scripts/support-bundle.sh
```

The archive contains build identity and explicitly allowlisted generated
quality evidence only. It excludes logs, credentials, endpoints, hostnames, IP
addresses, clipboard contents, screenshots, and user files. Inspect the
generated manifest before sharing it. This archive proves what metadata was
captured; it does not prove that the identified build passed a runtime,
physical-device, off-site, CI, or release gate. New diagnostic fields require
an explicit privacy review and an allowlist update; never add raw exceptions or
session payloads.

For release-oriented local artifacts:

```bash
./scripts/package-desktop.sh
# or, when current Rust release binaries already exist and only the CLI bundle is needed:
SKIP_RUST=1 SKIP_GRADLE=1 ./scripts/package-desktop.sh
```

`package-desktop.sh` is fail-closed for the current desktop OS and writes
`dist/SHA256SUMS`, `dist/release-metadata.json`, and
`dist/artifact-identity.json`. It produces unsigned local artifacts only;
these files are identity/provenance observations, not signing, notarization,
CI, packaged-iOS, physical-device, or store evidence. The mobile build script
can produce native libraries/XCFrameworks, but the repository still has no
distributable signed iOS app shell.

## Security and contribution workflow

Read [`docs/SECURITY.md`](SECURITY.md) before changing authentication,
credential custody, protocol framing, relay routes, pairing, or host commands.
Report vulnerabilities through the repository's
[private security advisory form](https://github.com/bernaferrari/lumina/security/advisories/new),
not a public issue.

Before opening a change:

1. Link the relevant issue and describe what the change implements.
2. Keep native and Kotlin changes behind stable typed contracts; regenerate
   UniFFI bindings whenever an exported surface changes.
3. Add focused tests for malformed input, cancellation, reconnect, stale
   generations, permission denial, and bounded resource behavior as relevant.
4. Run formatting and the narrowest affected tests, then the broad local gate
   when the change crosses module boundaries.
5. Record unavailable runtime evidence as `unknown` or `unsupported`; do not
   promote CI, emulator, simulator, or same-LAN observations to release claims.

For changes that add or redistribute a component, check its license/notice
source (including `rust/lumina-sunshine/NOTICE-STARFIRE` where applicable),
record any upstream modification, and keep the distribution status in
`docs/DISTRIBUTION.md` truthful. Documentation changes should link to a
repeatable local command or to an evidence-manifest entry rather than using a
version number, commit title, or badge as proof.
