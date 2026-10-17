# Distribution

Lumina's first release targets an Arch/Omarchy x86_64 sharing host and native
viewers. Release assets are versioned on GitHub; host manifests are signed with
the project's update key. A draft is a test candidate, not an anonymous download
or a stable update. Source builds and local packages remain available for
platforms whose distribution credentials are not configured.

| Channel | Deliverable | Release gate |
| --- | --- | --- |
| **Omarchy host** | Versioned Arch/Omarchy x86_64 archive and signed update manifest | Successful release build, public repository, published release, clean-machine install and session checks |
| **macOS** | Developer ID signed and notarized `.dmg` | Distribution certificate and notarization credentials; publishing stays disabled until configured |
| **Android** | APK, lint and release assembly in CI | Physical candidate acceptance and distribution signing |
| **iOS** | SwiftUI shell with embedded shared native framework | Signed app packaging and device acceptance |
| **Windows** | Desktop source build | Signed installer and qualified host/viewer support |
| **Browser** | Optional viewer and native bridge | Separate interoperability qualification; not required for native Omarchy use |
| **Relay** | Self-hosted HTTPS signaling and TURN | Operator enrollment secret, TLS, durable state key and off-site acceptance |

A passing source test is not evidence that a signed package or an off-site
connection has been validated. The [changelog](CHANGELOG.md) distinguishes
implemented changes from completed release gates.
Use the [release checklist](RELEASE_CHECKLIST.md) to qualify a specific package.

## Self-host relay (operators)

The following is an operator configuration path, not a claim that the resulting
relay has been deployed or accepted on a public network. Use a private test
host first and keep the production environment file out of version control.

```bash
cp deploy/relay/prod.env.example deploy/relay/prod.env
# edit DOMAIN, TURN_SECRET, RELAY_STATE_KEY, EXTERNAL_IP, TLS paths
./scripts/onboard-relay-prod.sh
```

Point clients at `https://<DOMAIN>` in **Settings → Relay URL** or ship default in `config/default.yaml`:

```yaml
connectivity:
  relayUrl: https://relay.example.com
```

Clients call `GET /v1/bootstrap` on discover to pull STUN/TURN automatically.

`RELAY_STATE_KEY` protects durable device, session, transfer, and TOTP secrets
with ChaCha20-Poly1305. It must decode to 32 bytes and should be stored in your
secret manager, outside the relay data volume. Back it up securely: rotating or
losing the key without migrating the database invalidates encrypted relay
credentials. Development installs that omit it create an owner-only
`relay.key` sidecar next to the SQLite file.

**Packaged default relay:** set `LUMINA_DEFAULT_RELAY_URL=https://relay.example.com` at app launch (`LuminaConfigDefaults` in domain). Dev `config/default.yaml` ships `relayUrl: http://127.0.0.1:8080` for local `docker compose` / `demo-relay`.

For the independently paired local developer demo, see [Local relay demo](RELAY_DEMO.md).

**Web viewer through a trusted local bridge:** export a private pairing profile for an enrolled device, then let the gateway read that file. Its certificate pin and private credential authenticate the native host:

```bash
cargo run -p lumina-web-gateway --manifest-path rust/Cargo.toml -- \
  --pairing-file "$HOME/.lumina/quick-share/pairing.lumina"
```

The browser connects to `ws://127.0.0.1:8090` and receives decrypted frames (`e2ee_mode: gateway-native-fs`). The gateway machine and browser hop must be trusted. Every bind, loopback included, requires an access token: the gateway reads `LUMINA_GATEWAY_ACCESS_TOKEN`, then `--access-token-file` (mode 0600; a missing file receives a generated token), otherwise generates one per run. At startup it prints `<viewer-url>#gateway=<ws url>&gatewayToken=<token>` (`--viewer-url`, default `http://127.0.0.1:8080/`); open that URL. Only the viewer's origin and `--allowed-origin` entries may connect, and the Host header must be localhost, a loopback IP, the bound IP or an `--allowed-host` name. `--access-token` still works but exposes the token to other local users through `ps`.

**First-run (desktop):** when no saved config exists, the app seeds connectivity from `config/default.yaml` in the working directory (relay URL, STUN/TURN). Export current settings: `ConfigRepository.exportToYaml()` (operators / future UI).

## Developer onboarding (replaces `onboard-host.sh` for users)

In-app: **Share this computer** → host wizard → optional relay URL step → registration + 9-digit ID.

Script `scripts/onboard-host.sh` remains for power users / scripted setups only
(see also [`WAN_SOAK.md`](WAN_SOAK.md), which uses it as a manual soak option).

## Local desktop packages

macOS bundle versions use `(major + 1).minor.patch`: for example, source
`0.1.0-SNAPSHOT` packages as `1.1.0`, and source `1.0.0` packages as `2.0.0`.
This monotonic mapping satisfies jpackage's positive-major requirement without
declaring a new product release. The app's runtime identity and native build ID
retain the canonical normalized source version (`0.1.0` in the first example).
Other desktop platforms use that canonical version for packaging too.

The trimmed desktop Java runtime includes the modules reported by
`./gradlew :app:desktop:suggestModules`, including `java.sql` for startup database
initialization. Re-run that check when changing JVM dependencies; successful
tests on a full developer JDK do not prove that the packaged runtime can launch.

**One-click packaging (host bundle + Compose installer):**

```bash
./scripts/package-desktop.sh
# artifacts under ./dist/: exactly one native installer for the current OS,
# a CLI host bundle, and SHA256SUMS
```

The command is intentionally fail-closed. It rebuilds the Rust release workspace,
requires the current platform's `lumina-host-agent` and `lumina_ffi` library,
removes stale installer output, runs only the current platform's package task, and
rejects a missing or implausibly small installer. The packaged app extracts the
embedded host agent to its managed runtime directory and restores its executable
permission on Unix platforms.

Linux packaging also produces
`lumina-native-cpu-linux-ARCH-VERSION.tar.gz`. This contains the CPU H.264 host,
mandatory Landlock launcher, per-user service installer and matching release/hash
contracts. Extract it on the logged-in Omarchy computer and run `./install.sh`;
no Rust toolchain or source checkout is required on that computer. Explicit
`--pairing-address HOST:4434` creates a private first-device invitation;
existing identity and trust cannot be replaced by that option. Transfer the
invitation privately and review its identity/permissions in Lumina. See the
[native CPU installation guide](native-cpu-engine.md#build-and-launch-on-linux).
The Linux CLI quick-share bundle uses the same launcher and CPU codec.

CLI-only host bundle (no Gradle):

```bash
SKIP_GRADLE=1 ./scripts/package-desktop.sh
./dist/lumina-host-bundle/share-screen.sh
# if the LAN address cannot be detected, provide this computer's reachable address:
ADVERTISE_ADDRESS=192.168.1.20:4433 ./dist/lumina-host-bundle/share-screen.sh
```

`SKIP_RUST=1` is only safe when current release binaries already exist. Gradle
packaging still verifies those binaries and fails when they are absent.
On Linux it also requires a current `build/native-cpu` payload (or
`LUMINA_CPU_STAGE`); the CPU package rejects a missing launcher, wrong version
or failed synthetic H.264 encoder probe before creating its archive.

First run saves a private pairing profile at `~/.lumina/quick-share/pairing.lumina`.
Import it in Lumina on the viewing device using a trusted transfer. The profile
contains credentials; share it only with the authorized viewer. The host
identity, independently enrolled device and profile are reused on later runs.

For local QA before signing/notarization:

```bash
SKIP_MOBILE=1 ./scripts/build-rust.sh release
./gradlew :app:desktop:packageDmg --no-daemon # macOS
# use packageMsi on Windows or packageDeb on Linux
```

Artifacts land under `app/desktop/build/compose/binaries/main/` (`dmg`, `msi`, `deb`) and are copied to `./dist/` by `package-desktop.sh`. macOS Gatekeeper will block unsigned builds until you sign and notarize. A locally produced installer is not a signed-distribution or clean-install result.

The optional [macOS signing and notarization workflow](macos-release.md)
prepares Developer ID artifacts. Recollect package checksums and identity after
notarization/stapling; those operations change the final DMG.

### Artifact identity manifest (LF-04/LF-42)

`package-desktop.sh` writes `dist/artifact-identity.json` beside `SHA256SUMS`.
The manifest records the source commit and worktree state, the installed Cargo
and Rust versions, the checked-in Gradle wrapper version, Android JNI ABI
library hashes, the UniFFI generated-binding identity, and a SHA-256 plus size
for every package artifact. Its `collection.mode` is
`local-filesystem-observation-only`; `collection.build_status` is
`not-recorded`, so the file is evidence of identity, not a claim that a build
or test ran.

To collect identity for an existing artifact without rebuilding or using the
network, run the collector directly:

```bash
./scripts/artifact-identity.sh \
  --output dist/artifact-identity.json \
  --artifact host-bundle=dist/lumina-host-bundle-$(uname -s | tr '[:upper:]' '[:lower:]').tar.gz
```

The collector requires explicit artifact paths and fails for missing files. It
does not invoke `cargo build`, `cargo run`, `gradle`, package managers, or
network tools. Its `collection.build_status` remains `not-recorded` even when
the path came from a local build. Run its focused fixture test with:

```bash
./scripts/test-artifact-identity.sh
```

## Omarchy host installer

For normal Omarchy installation, use the signed stable package route:

```bash
curl -fsSL https://raw.githubusercontent.com/bernaferrari/lumina/main/omarchy/install.sh | bash
```

It requires a public repository and a published stable release. The installer
verifies the update signature, exact archive size and checksum, and safe archive
contents before running the bundled installer. It installs the host, bar and
deferred updater; it never silently builds whatever source is on `main`.

Installation keeps existing identities and device grants. A reinstall refuses to
replace a running host. Missing input permissions produce an installed-but-not-ready
result, with the explicit `lumina-omarchy setup-input` action. That action asks for
administrator approval; log out and back in before checking readiness again.
See [Omarchy setup](../omarchy/README.md) and [release updates](updates.md).

For development before a stable release is public, testers with repository access
can run `LUMINA_INSTALL_FROM_SOURCE=1 bash omarchy/install.sh` from their checkout.
This is an explicit source build, not the release installer acceptance result.

The older `lumina-native-cpu-linux-ARCH-VERSION.tar.gz` and
`scripts/setup-omarchy.sh` routes remain separate developer/operator workflows.
They manage different user services; do not layer them over the bar-managed host.
Existing installations must use their own matching installer. The standalone
CPU [installation guide](native-cpu-engine.md#build-and-launch-on-linux) and
[enrollment/update proof](native-cpu-engine.md#standalone-enrollment-acceptance-2026-10-04)
document that route without establishing acceptance of the newer stable package.

## Local operator/contributor checklist

Before sharing a build or asking for help, capture only the evidence needed for
the question:

```bash
./scripts/release-metadata.sh --check
./scripts/support-bundle.sh
```

For a package, also retain `dist/SHA256SUMS`,
`dist/release-metadata.json`, and `dist/artifact-identity.json`. These identify
the source and files observed on one machine; they do not attest to signing,
notarization, CI, physical devices, an iOS app shell, or off-site behavior.

For the supported Linux CPU path, preview `./install.sh --pairing-address
HOST:4434 --dry-run` from the extracted standalone bundle before installing.
The host `--doctor` command from [`omarchy-host.md`](omarchy-host.md) can inspect
prerequisites inside the logged-in graphical session; a successful doctor
check is not a remote-session acceptance result.

Native Omarchy streaming is independent of Sunshine. Sunshine interoperability,
other Linux compositors, Windows packages and public relay operation require
their own acceptance evidence. The iOS framework and unsigned app shell are not
App Store distribution. Current physical-device, sustained-use and signed macOS
update gates remain distinct from source tests. Use `CAPABILITY_EVIDENCE.md` and its JSON companion
for the per-capability result vocabulary (`verified`, `partial`, `unsupported`,
`unknown`).
