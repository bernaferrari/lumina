# Contributor and operator guide

This repository is an engineering beta. Source implementations, local tests,
simulator observations, and release support are separate claims; the current
status of platform claims is recorded in
[`CAPABILITY_EVIDENCE.json`](CAPABILITY_EVIDENCE.json).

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
an app-shell or physical-device acceptance result.

For a focused change, prefer the smallest relevant gate:

```bash
cargo test --manifest-path rust/Cargo.toml -p lumina-core --lib
cargo test --manifest-path rust/Cargo.toml -p lumina-host-agent --all-targets
./gradlew :shared:connectivity:desktopTest :shared:engine:desktopTest :shared:ui:desktopTest --no-daemon
```

Run `make test` before a broad merge. Do not turn a missing platform toolchain,
failed CI job, or unavailable physical device into a passing evidence record.

## Module and extension boundaries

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

## Diagnostics and privacy

Generate the allowlist-only support archive with:

```bash
./scripts/support-bundle.sh
```

The archive contains build identity and generated quality evidence only. It
excludes logs, credentials, endpoints, hostnames, IP addresses, clipboard
contents, screenshots, and user files. New diagnostic fields require an
explicit privacy review and an allowlist update; never add raw exceptions or
session payloads.

## Security and contribution workflow

Read [`docs/SECURITY.md`](SECURITY.md) before changing authentication,
credential custody, protocol framing, relay routes, pairing, or host commands.
Report vulnerabilities through the repository's
[private security advisory form](https://github.com/bernaferrari/luminaflex/security/advisories/new),
not a public issue.

Before opening a change:

1. Run `bd prime`, claim or create the relevant issue, and keep the issue notes
   aligned with what was actually implemented.
2. Keep native and Kotlin changes behind stable typed contracts; regenerate
   UniFFI bindings whenever an exported surface changes.
3. Add focused tests for malformed input, cancellation, reconnect, stale
   generations, permission denial, and bounded resource behavior as relevant.
4. Run formatting and the narrowest affected tests, then the broad local gate
   when the change crosses module boundaries.
5. Record unavailable runtime evidence as `unknown` or `unsupported`; do not
   promote CI, emulator, simulator, or same-LAN observations to release claims.

The repository's root `AGENTS.md` is authoritative for session completion and
beads synchronization requirements.
