# Distribution (Chrome Remote Desktop parity — P6)

End users cannot complete the CRD experience without installable artifacts. Engineering checklist:

| Channel | Deliverable | Status |
|---------|-------------|--------|
| **macOS** | Signed `.dmg` or Mac App Store; notarized host + viewer | Unsigned DMG build verified; signing planned |
| **Windows** | Signed MSI/MSIX; auto-update channel | Planned |
| **Android** | Play Store listing; MediaProjection disclosures | Planned |
| **iOS** | App Store viewer (host optional) | Planned |
| **Chrome** | [Chrome Web Store](https://chrome.google.com/webstore) extension (not “Load unpacked”) | Planned |
| **Relay** | Hosted HTTPS relay with TURN (`GET /v1/bootstrap`) | Self-host via `docker-compose.prod.yml` today |

## Self-host relay (operators)

```bash
cp infra/relay/prod.env.example infra/relay/prod.env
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

**Web viewer + forward-secret host path:** start the local bridge with the device password so the gateway runs the native X25519 handshake:

```bash
cargo run -p lumina-web-gateway --manifest-path rust/Cargo.toml -- \
  --host 127.0.0.1:4433 --device-password "$DEVICE_PASSWORD"
```

Browser then connects to `ws://127.0.0.1:8090` and receives decrypted frames (`e2ee_mode: gateway-native-fs`).

**First-run (desktop):** when no saved config exists, the app seeds connectivity from `config/default.yaml` in the working directory (relay URL, STUN/TURN). Export current settings: `ConfigRepository.exportToYaml()` (operators / future UI).

## Developer onboarding (replaces `onboard-host.sh` for users)

In-app: **Share this computer** → host wizard → optional relay URL step → registration + 9-digit ID.

Script `scripts/onboard-host.sh` remains for power users / scripted setups only
(see also [`WAN_SOAK.md`](WAN_SOAK.md), which uses it as a manual soak option).

## Unsigned desktop builds (P6 engineering)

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

CLI-only host bundle (no Gradle):

```bash
SKIP_GRADLE=1 ./scripts/package-desktop.sh
./dist/lumina-host-bundle/share-screen.sh
# optional FS web path:
DEVICE_PASSWORD=secret ./dist/lumina-host-bundle/share-screen.sh
```

`SKIP_RUST=1` is only safe when current release binaries already exist. Gradle
packaging still verifies those binaries and fails when they are absent.

For local QA before signing/notarization:

```bash
SKIP_MOBILE=1 ./scripts/build-rust.sh release
./gradlew :app:desktop:packageDmg --no-daemon # macOS
# use packageMsi on Windows or packageDeb on Linux
```

Artifacts land under `app/desktop/build/compose/binaries/main/` (`dmg`, `msi`, `deb`) and are copied to `./dist/` by `package-desktop.sh`. macOS Gatekeeper will block unsigned builds until you sign and notarize.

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
network tools. Run its focused fixture test with:

```bash
./scripts/test-artifact-identity.sh
```
