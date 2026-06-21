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
# edit DOMAIN, TURN_SECRET, EXTERNAL_IP, TLS paths
./scripts/onboard-relay-prod.sh
```

Point clients at `https://<DOMAIN>` in **Settings → Relay URL** or ship default in `config/default.yaml`:

```yaml
connectivity:
  relayUrl: https://relay.example.com
```

Clients call `GET /v1/bootstrap` on discover to pull STUN/TURN automatically.

**Packaged default relay:** set `LUMINA_DEFAULT_RELAY_URL=https://relay.example.com` at app launch (`LuminaConfigDefaults` in domain).

**First-run (desktop):** when no saved config exists, the app seeds connectivity from `config/default.yaml` in the working directory (relay URL, STUN/TURN). Export current settings: `ConfigRepository.exportToYaml()` (operators / future UI).

**Settings (developer mode):** **Copy connectivity settings (YAML)** copies relay/STUN/TURN defaults to the clipboard for support or `loadFromYaml`.

## Developer onboarding (replaces `onboard-host.sh` for users)

In-app: **Share this computer** → host wizard → optional relay URL step → registration + 9-digit ID.

Script `scripts/onboard-host.sh` remains for CI and power users only.

## Unsigned desktop builds (P6 engineering)

For local QA before signing/notarization:

```bash
./scripts/build-rust.sh
./gradlew :app:desktop:packageDmg :app:desktop:packageMsi :app:desktop:packageDeb --no-daemon
```

Artifacts land under `app/desktop/build/compose/binaries/main/` (`dmg`, `msi`, `deb`). macOS Gatekeeper will block unsigned builds until you sign and notarize.