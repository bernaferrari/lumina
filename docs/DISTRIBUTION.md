# Distribution (Chrome Remote Desktop parity — P6)

End users cannot complete the CRD experience without installable artifacts. Engineering checklist:

| Channel | Deliverable | Status |
|---------|-------------|--------|
| **macOS** | Signed `.dmg` or Mac App Store; notarized host + viewer | Planned |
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

Script `scripts/onboard-host.sh` remains for CI and power users only.

## Unsigned desktop builds (P6 engineering)

**One-click packaging (host bundle + Compose installer):**

```bash
./scripts/package-desktop.sh
# artifacts under ./dist/  (DMG/MSI/DEB when Gradle supports the OS,
# plus dist/lumina-host-bundle/share-screen.sh for LAN host without the full UI)
```

CLI-only host bundle (no Gradle):

```bash
SKIP_GRADLE=1 ./scripts/package-desktop.sh
./dist/lumina-host-bundle/share-screen.sh
# optional FS web path:
DEVICE_PASSWORD=secret ./dist/lumina-host-bundle/share-screen.sh
```

For local QA before signing/notarization (Gradle only):

```bash
./scripts/build-rust.sh
./gradlew :app:desktop:packageDmg :app:desktop:packageMsi :app:desktop:packageDeb --no-daemon
```

Artifacts land under `app/desktop/build/compose/binaries/main/` (`dmg`, `msi`, `deb`) and are copied to `./dist/` by `package-desktop.sh`. macOS Gatekeeper will block unsigned builds until you sign and notarize.
