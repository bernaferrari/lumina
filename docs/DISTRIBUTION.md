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
connection has been validated. The [changelog](../CHANGELOG.md) distinguishes
implemented changes from completed release gates.
Use the [release checklist](RELEASE_CHECKLIST.md) to qualify a specific package and [Connection support](CAPABILITY_EVIDENCE.md#connection-support) for current transport behavior.

## Cutting a release

A pushed `vX.Y.Z` tag drives
[`release-host.yml`](../.github/workflows/release-host.yml). Its `prepare` job
refuses the tag unless the tagged commit is already on `main`, the version equals
the committed release metadata (`scripts/release-metadata.sh`) and
`CHANGELOG.md` has a dated `## [X.Y.Z] - YYYY-MM-DD` entry
(`scripts/check-release-version.py`). Both preparation and publication require
the latest push run of `ci.yml` on `main` for the exact checked-out commit to
have completed successfully. If it is pending or failed, rerun the release
after CI passes. The host is then built in a digest-pinned
Arch container against a dated Arch Linux Archive snapshot, a CycloneDX SBOM is
generated for the shipped feature set, and the `publish` job (behind the
`release` environment) signs the update metadata, records build-provenance and
SBOM attestations, and creates the GitHub release with the changelog entry as
its notes. The macOS DMG is included for tag pushes only when the repository
variable `LUMINA_RELEASE_MACOS` is `true` and the Developer ID and notarization
secrets exist; otherwise only the Linux host ships.

The source tree is prepared for **0.1.1**: every version source reads 0.1.1
(`lumina.version`/`lumina.versionCode=2` in `gradle.properties`, the Rust
workspace, both podspecs and the browser extension manifest; Android and iOS
derive theirs from `gradle.properties`). No earlier version was tagged.

Prerequisites, once: a `release` environment holding the
`LUMINA_UPDATE_PRIVATE_KEY` secret (its public half is
`distribution/updates/update-public.pem`), and no leftover draft release named
`v0.1.1` (a draft "Linux host candidate" exists; delete or rename it in the
GitHub UI first, because the workflow creates the release itself).

Release commands for 0.1.1, run by a maintainer from a clean checkout:

```bash
git switch main
git pull --ff-only
./scripts/release-metadata.sh --check

# Date the entry: "## [0.1.1] - Unreleased" becomes "## [0.1.1] - $(date +%F)",
# keeping the empty "## [Unreleased]" section above it.
${EDITOR:-vi} CHANGELOG.md
python3 scripts/check-release-version.py 0.1.1

git add CHANGELOG.md
git commit -m "Release 0.1.1"
git push origin main
# Wait for CI on this commit to pass, then tag exactly that commit:
git tag -a v0.1.1 -m "Lumina 0.1.1"     # or git tag -s with a signing key
git push origin v0.1.1
```

Approve the `publish` job in the `release` environment when the build jobs
finish. Afterwards, check what was published:

```bash
gh release view v0.1.1
gh release download v0.1.1 --pattern 'lumina-host-linux-*.tar.gz' --dir /tmp/lumina-0.1.1
gh attestation verify /tmp/lumina-0.1.1/lumina-host-linux-x86_64-0.1.1.tar.gz --repo bernaferrari/lumina
```

To re-run a failed release without a new tag, dispatch the workflow from `main`
with `version: 0.1.1` (the tag must not have a published release yet). For the
next version, bump every source listed above together (`lumina.versionCode`
increases by one), add a new `## [X.Y.Z] - Unreleased` entry, and confirm with
`./scripts/release-metadata.sh --check`.

Before a release, also refresh the pinned Arch image and archive date together in
`release-host.yml` (`container:` digest and `ARCH_ARCHIVE_DATE`) so the host links
against current Omarchy libraries.

## Android release builds

`./gradlew :app:android:assembleRelease` produces an R8-minified,
resource-shrunk APK. `app/android/proguard-rules.pro` keeps the UniFFI bindings
(`uniffi.lumina_ffi`) and JNA intact: JNA direct mapping finds native functions
by method name, reads `Structure` fields by name and finds callbacks by
reflection, so obfuscating them fails only at runtime. Keep
`app/android/build/outputs/mapping/release/mapping.txt` for each published build
to read crash traces.

Signing material never lives in the repository. Supply it as Gradle properties
(for example in `~/.gradle/gradle.properties`) or environment variables:

| Gradle property | Environment variable |
| --- | --- |
| `lumina.android.signing.storeFile` | `LUMINA_ANDROID_KEYSTORE` |
| `lumina.android.signing.storePassword` | `LUMINA_ANDROID_KEYSTORE_PASSWORD` |
| `lumina.android.signing.keyAlias` | `LUMINA_ANDROID_KEY_ALIAS` |
| `lumina.android.signing.keyPassword` | `LUMINA_ANDROID_KEY_PASSWORD` |

Without a keystore the release APK is unsigned
(`android-release-unsigned.apk`), which is what CI builds and checks. To install
an R8 build on a test phone, add `-Plumina.android.signing.debugFallback=true`
to sign it with the debug key.

For Play, build the current release native libraries and run the signed bundle
check with your upload key configured.

```bash
MOBILE_SCOPE=android ./scripts/build-rust-mobile.sh release
./gradlew :app:android:verifyPlayBundle
```

The check reads the `.aab` under `app/android/build/outputs/bundle/release/`,
verifies every payload signature, and checks for both supported native ABIs.

The app targets API 36 (Google Play's 2026 requirement). The behaviour changes
it implies were reviewed: the app already draws edge to edge with
`enableEdgeToEdge()` (the API 35 opt-out is gone at 36), back navigation uses
`OnBackPressedDispatcher`/`BackHandler` rather than `onBackPressed` or
`KEYCODE_BACK` (predictive back), no activity locks orientation or resizability
(ignored on large screens at 36), and screen sharing runs as a
`mediaProjection` foreground service started after consent. API 37 is not
targeted yet because Android 17's behaviour changes, including local-network
access restrictions relevant to LAN discovery, are unqualified.

## iOS release archive

Set `LUMINA_IOS_DEVELOPMENT_TEAM` to the Apple team ID whose signing identity
and provisioning profile are available to Xcode. Run `./scripts/build-ios-app.sh
archive` to build and verify a signed device archive. The default destination is
`app/ios/build/archives/`. Set `LUMINA_IOS_ARCHIVE_PATH` to use a different, unused
archive path. Open the archive in Xcode Organizer for distribution.

## Dependency channels

Compose Multiplatform, Material 3 and Navigation 3 versions are an explicit
decision recorded here; see the catalog in `gradle/libs.versions.toml`.

- **Compose Multiplatform** (runtime, UI, foundation, animation, resources and the
  Gradle plugin): **1.12.2**, the newest stable release. The project previously
  used 1.13.0-alpha01; nothing in the code needs 1.13.
- **Material 3: 1.12.0-alpha03, a pre-release kept on purpose.** JetBrains' newest
  stable Material 3 is 1.9.0, which lacks `DropdownMenuPopup` (used by
  `OmarchyDropdownMenu`); that API first ships in 1.11.0-alpha. 1.12.0-alpha03 is the
  Material 3 build aligned with the stable 1.12 Compose line (it depends on runtime
  1.12.0-beta01, which resolves to 1.12.2). Move to a stable Material 3 as soon as
  one at 1.11 or later is published.
- **Navigation 3: 1.1.2**, the newest stable release (previously 1.2.0-beta01).
- `material-icons-extended` stays at 1.7.3, the last release of that artifact.

These versions compile for desktop, Android, and the iOS simulator. Device and
store qualification are tracked in the release checklist.

**Gradle dependency verification is not enabled.** `gradle/verification-metadata.xml`
must list every artifact that every CI job resolves, and several are host-specific:
Skiko natives per OS and architecture for Compose Desktop, AAPT2 per host OS, the
Kotlin/Native toolchain and its dependencies, and the Windows-only packaging
inputs. Only the macOS set can be generated on a developer Mac; a file generated
there fails the Linux and Windows jobs, and any missing entry breaks a build. The
current safeguards are exact versions in the catalog (no dynamic or `+` versions),
repositories limited to Google Maven, Maven Central and the Gradle Plugin Portal
(plugins only), a pinned `distributionSha256Sum` for the Gradle wrapper with
wrapper validation by `gradle/actions/setup-gradle`, and the dependency graph
submitted to GitHub for vulnerability alerts. To adopt verification, run
`./gradlew --write-verification-metadata sha256` with the full task set of each
CI job on its own OS, merge the results into one file and commit it together with
a CI step that fails on verification errors.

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

### Choosing ICE servers

A standalone relay with neither `STUN_URLS` nor the older `STUN_URL` set
advertises Google's public `stun:stun.l.google.com:19302`. Development Compose
also includes loopback STUN. The production Compose override uses your own
domain. To control discovery, set the following values in the relay's effective
environment and restart it before connecting new sessions.

| Desired behavior | `STUN_URLS` | `TURN_URLS` |
| --- | --- | --- |
| Private discovery and relay | `stun:ice.example.org:3478` | `turn:ice.example.org:3478` |
| TURN only | Empty string | Your TURN URLs |
| Host candidates only | Empty string | Empty string |

Each plural variable accepts a comma-separated list. An explicitly empty
variable overrides the corresponding singular variable and disables that
service. For example, run `STUN_URLS='' TURN_URLS='' docker compose -f deploy/compose.yml up -d`
for host-only development. Compose overrides may set their own values, so
check the effective relay environment when using additional files.

Host-only peers need a direct network path and may fail across NAT. Configure
TURN credentials when using TURN. New clients add no public STUN servers of
their own. An explicit empty `iceServers` array replaces previously saved ICE
servers. A legacy response omitting the field can still use native local settings.
Reconnect existing sessions after changing the list. A native host that learns
of a switch to host-only ICE during a restart closes the previous connection
because its WebRTC library cannot clear an existing server list in place.

`RELAY_STATE_KEY` protects durable device, session, transfer, and TOTP secrets
with ChaCha20-Poly1305. It must decode to 32 bytes and should be stored in your
secret manager, outside the relay data volume. Back it up securely: rotating or
losing the key without migrating the database invalidates encrypted relay
credentials. Development installs that omit it create an owner-only
`relay.key` sidecar next to the SQLite file.

**Packaged default relay:** set `LUMINA_DEFAULT_RELAY_URL=https://relay.example.com` at app launch (`LuminaConfigDefaults` in domain). Dev `config/default.yaml` ships `relayUrl: http://127.0.0.1:8080` for local `docker compose -f deploy/compose.yml` / `demo-relay`.

For the independently paired local developer demo, see [Local relay demo](RELAY_DEMO.md).

### Browser gateway setup

On a trusted computer, start the gateway with the private pairing file exported by the host. It accepts the compact QR invitation and the full certificate profile. On Unix, keep the file private (mode 0600).

```bash
lumina-web-gateway --local-viewer --pairing-file pairing.lumina
```

Open the viewer link printed in that terminal on the same computer and choose **Connect**. The gateway serves the bundled viewer on a loopback port. Closing the gateway stops both the viewer server and the connection. From a source checkout, substitute `cargo run --locked --manifest-path rust/Cargo.toml -p lumina-web-gateway --` for `lumina-web-gateway`.

On a managed Linux host that already has sharing enabled, you can pair the gateway and start the local viewer in one command:

```bash
lumina-host-agent share pair --plain | lumina-web-gateway --local-viewer --pairing-file -
```

For an existing viewer deployment, omit `--local-viewer` and set `--viewer-url` to its URL. The browser connects to `ws://127.0.0.1:8090` and receives decrypted frames (`e2ee_mode: gateway-native-fs`). The gateway machine and browser hop must be trusted. Every bind, loopback included, requires an access token: the gateway reads `LUMINA_GATEWAY_ACCESS_TOKEN`, then `--access-token-file` (mode 0600; a missing file receives a generated token), otherwise generates one per run. At startup it prints `<viewer-url>#gateway=<ws url>&gatewayToken=<token>` (`--viewer-url`, default `http://127.0.0.1:8080/` for an external viewer); open that URL. Only the viewer's origin and `--allowed-origin` entries may connect, and the Host header must be localhost, a loopback IP, the bound IP or an `--allowed-host` name. `--access-token` still works but exposes the token to other local users through `ps`.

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
`./gradlew :app:desktop:suggestRuntimeModules`, including `java.sql` for startup database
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
can run `bash omarchy/install-source.sh --from-checkout` from their checkout.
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
