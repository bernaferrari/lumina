# Release updates

Lumina uses this repository's **GitHub Releases** for stable updates. There is no
separate update server. Downloads are verified against the Ed25519 public key in
`distribution/updates/update-public.pem`; a checksum alone is not sufficient.

## Linux sharing host

The Omarchy installer adds `lumina-update` and a user timer. The bar's **Updates**
row and the desktop app's **Settings → Updates** check or install a release.
Automatic installation is off initially; enable **Update automatically** to
install verified releases when no device is connected. Metadata checks run about
hourly. A queued update retries about every two minutes, with a little jitter.

Updates replace only `~/.local/bin/lumina-host-agent` and Lumina's managed bar and
updater files. The sharing unit, port, options, identity, authorized devices,
pending approvals and pairing credentials remain in place. No compositor,
graphics driver, firewall or input permissions are changed.

Each authenticated or authenticating direct/relay connection holds the same
cross-process lock for its complete lifetime, including controller-only sessions
and file transfers. Installation needs that lock exclusively. New admissions and
sharing commands wait until installation and startup validation have finished.
The idle host restarts with its existing service configuration. A failed startup
restores the previous binary and updater runtime. A durable journal allows a
later updater invocation to recover after an interrupted installation.

Hosts installed before this protection existed require sharing to be turned off
once for their first update. Lumina will explain this instead of stopping an
unprotected running host. Source reinstalls also require sharing to be off and
never overwrite a running executable. Installations managed by the older native
CPU or host service installers must use their own installer.

The first release job builds **Arch/Omarchy x86_64** binaries. Other Linux
distributions and architectures are not claimed to be compatible. The update
manifest format also accommodates a future `linux-aarch64` artifact.

A private repository or draft release cannot serve the anonymous update feed.
Keep candidates in draft until the [release checklist](RELEASE_CHECKLIST.md) is
complete and the owner chooses to make them public. A missing stable feed is
reported as “No updates published yet”; it does not mean a candidate was tested
or that a download is ready for everyone.

Useful commands:

```bash
lumina-update check
lumina-update apply
lumina-update status
lumina-update automatic on
lumina-update cancel
```

## macOS app

Packaged apps embed checksum-pinned **Sparkle 2.10.0**, the release public key and
an HTTPS appcast from GitHub Releases. **Settings → Updates** opens Sparkle's native
update flow. Checks can run automatically; installing remains an explicit choice.
Checks reserve the app against new connections, and wait while any viewing
session or local sharing process is alive. This includes an app in the background.
Sparkle replaces the app bundle; settings, credentials and pairing live outside it.
Source/Hot Reload builds have no embedded release updater and say so in Settings.

The initial macOS distribution is Apple silicon, macOS 13 or newer. An appcast
hardware filter prevents advertising this package to Intel Macs. Developer ID
signing, notarization and exact package-content verification are required before
publishing. **macOS publishing remains gated until those credentials exist.**
Embedding and ad-hoc signing locally does not establish a notarized update cycle.
See [macOS release gates](macos-release.md).

## Publishing

Run **Publish signed Lumina release** (`release-host.yml`) manually on `main`,
with a stable version matching the committed release metadata. Bump that version
before every release. The workflow builds and tests the Linux host, signs its
manifest, and publishes versioned archives and metadata in one new GitHub Release.
It does not replace an existing release. With no published release, clients report
“No updates published yet.”

The signing key is stored as repository secret `LUMINA_UPDATE_PRIVATE_KEY`. Its
local private backup is outside the checkout, at
`~/.lumina/release-signing/update-ed25519.pem`. Preserve that backup privately:
deployed clients pin its public counterpart. Do not regenerate or casually rotate
the trust anchor, and never upload the private file as a release artifact.

```bash
gh secret set LUMINA_UPDATE_PRIVATE_KEY \
  --repo bernaferrari/lumina \
  < "$HOME/.lumina/release-signing/update-ed25519.pem"
gh workflow run release-host.yml --ref main -f version=YOUR_COMMITTED_VERSION
```

The optional **include_macos** workflow input is false by default. Enabling it
requires all of these secrets in the repository or `release` environment:

| Secret | Value |
| --- | --- |
| `LUMINA_MACOS_CERTIFICATE_BASE64` | Base64-encoded Developer ID Application `.p12` |
| `LUMINA_MACOS_CERTIFICATE_PASSWORD` | The `.p12` password |
| `LUMINA_MACOS_SIGNING_IDENTITY` | Full `Developer ID Application: … (TEAMID)` identity |
| `LUMINA_MACOS_TEAM_ID` | Expected signing team |
| `LUMINA_NOTARY_PRIVATE_KEY` | App Store Connect notarization API `.p8` contents |
| `LUMINA_NOTARY_KEY_ID` | API key ID |
| `LUMINA_NOTARY_ISSUER_ID` | API issuer ID |

The job imports credentials into an ephemeral keychain, builds, verifies,
notarizes and staples the exact package, then uploads it for the signing job.
Credential setup or notarization failure blocks publication. Linux-only later
releases carry forward the prior signed macOS feed, preserving its download URL;
they do not erase or relabel the last macOS update.

For a local release, `scripts/publish-update.py package-host --release-source`
builds the host from the selected clean commit and creates its archive.
`metadata` signs the manifest and appcast and can include a macOS DMG that
passed the notarization and release checks. Follow the
[release checklist](RELEASE_CHECKLIST.md) to qualify and verify the exact archive.

## Verification

The one-command Omarchy installer uses the same pinned key, stable manifest,
bounded download and safe archive checks as updates. It installs a versioned
package, with no automatic source-build fallback. `LUMINA_INSTALL_FROM_SOURCE=1`
selects the developer route explicitly. Reinstallation requires sharing to be off
and keeps the existing pairing files.

`python3 scripts/test-release-installer.py` checks a signed bootstrap, tampering,
unsafe archives, missing installers, unsupported architectures and actual
installation into disposable homes with active-host and permission failures.

`python3 scripts/test-host-updates.py` exercises actual Ed25519 verification,
download tampering, session deferral, downgrade rejection, rollback, crash
recovery, pairing retention, source reinstall safety and macOS feed continuity.
The Rust admission-lock test and desktop reservation tests separately prove the
host and app use their update guards. These tests do not replace testing a
published package on a clean machine or a signed macOS update end to end.
