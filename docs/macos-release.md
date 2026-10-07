# macOS signing and release gate

Local packaging is unsigned by default. The optional signing path below is
implemented, but no Developer ID signed or notarized Lumina release has been
validated yet. A successful source build or local DMG is insufficient evidence
for distributing the app to other people.

## Sign a package with an existing Developer ID

The packaging machine must already have the intended **Developer ID Application**
certificate and private key. Set its exact certificate name explicitly:

```bash
export CODESIGN_IDENTITY='Developer ID Application: Your publisher name (TEAMID)'
./scripts/package-desktop.sh
```

`CODESIGN_KEYCHAIN` optionally names an existing signing keychain file. Neither
the build nor the helper creates credentials, chooses an arbitrary certificate,
or uses ad-hoc signing as a publisher identity.

Existing Compose Gradle properties take precedence:

| Property | Environment fallback | Behavior |
| --- | --- | --- |
| `compose.desktop.mac.signing.identity` | `CODESIGN_IDENTITY` | Explicit certificate name; Compose also accepts the name without the Developer ID Application prefix |
| `compose.desktop.mac.signing.keychain` | `CODESIGN_KEYCHAIN` | Optional existing keychain path |
| `compose.desktop.mac.sign` | Identity present | Explicit `false` disables signing even when an environment identity is set |

For example, local QA can explicitly disable signing with
`./gradlew :app:desktop:packageDmg -Pcompose.desktop.mac.sign=false`.
If signing is explicitly enabled without an identity, packaging fails.

For exact installer inspection, retain jpackage's prepared app in a fresh empty
folder on the packaging machine:

```bash
PACKAGE_TEMP="$(mktemp -d "${TMPDIR:-/tmp}/lumina-jpackage.XXXXXX")"
LUMINA_MAC_PACKAGE_TEMP_DIR="$PACKAGE_TEMP" ./scripts/package-desktop.sh
```

The equivalent Gradle property is `lumina.macPackageTempDir`. The retained final
app is the single `Lumina.app` beneath `$PACKAGE_TEMP/images/image-*`. Supply
that app to the commands below and retain its tree fingerprint with the DMG
checksum. jpackage leaves this temporary tree for its owner to remove later.
Unsigned app images intentionally gain `Contents/app/.package` and receive new
ad-hoc signatures during installer preparation, so the original
`compose/binaries/main/app/Lumina.app` is a different byte identity in local QA.
The exact contents check still compares every file and symlink. Local unsigned
packages continue to fail the Developer ID and notarization release gates.

The build signs the staged host executable and FFI library before Compose copies
the resources into the app. Compose signs its JVM code, launcher and app bundle.
Both use signing timestamps and hardened runtime. The source Rust binaries are
not modified. These settings follow the installed Compose signing implementation
and [JetBrains signing guidance](https://github.com/JetBrains/compose-multiplatform/blob/master/tutorials/Signing_and_notarization_on_macOS/README.md).

## Notarize and verify explicitly

Use an existing `notarytool` keychain profile on a macOS machine with Xcode
command-line tools. Keep Apple account credentials outside the repository. The
profile must be configured separately by its owner; the helper accepts the
profile name and never receives an Apple ID or password. Apple documents this
[keychain profile workflow](https://developer.apple.com/documentation/security/customizing-the-notarization-workflow).

Run the helper against the retained final app and the exact DMG that will be shipped:

```bash
python3 scripts/macos-release.py notarize \
  --app "$PACKAGE_TEMP/images/image-REPLACE_WITH_ACTUAL_DIRECTORY/Lumina.app" \
  --dmg dist/Lumina-VERSION.dmg \
  --keychain-profile YOUR_EXISTING_PROFILE \
  --team-id YOUR_DEVELOPER_TEAM_ID
```

Replace the DMG filename and profile/team placeholders with the configured
release values. This command uploads the DMG to Apple and waits for the result.
It first verifies Developer ID signatures, hardened runtime and signing
timestamps for the app and both embedded native binaries. The app, native code
and DMG must belong to the same team. It verifies the image and compares the
contained app's exact bytes and symlink targets with the supplied app image using
a private read-only mount, which is detached on success or failure. A stale DMG
containing a different app fails before upload. It then requires `Accepted` in both the
submission result and its log, staples the DMG ticket, validates it, and checks
Gatekeeper assessments for the DMG and app.

Success writes `Lumina-VERSION.notarization.json` beside the DMG, recording the
accepted submission, team, warnings and SHA-256 of the final DMG. Review any
reported warnings. The receipt is evidence for those exact bytes; it does not
prove a clean-machine launch or streaming session.

Stapling changes DMG bytes. **Regenerate `SHA256SUMS` and artifact identity after
notarization**, retaining the other artifacts in the manifest. Do not publish
the hashes generated before stapling. The [distribution guide](DISTRIBUTION.md#artifact-identity-manifest-lf-04lf-42)
describes the identity collector.

The independent verification command performs no signing, upload or stapling:

```bash
python3 scripts/macos-release.py verify \
  --app "$PACKAGE_TEMP/images/image-REPLACE_WITH_ACTUAL_DIRECTORY/Lumina.app" \
  --dmg dist/Lumina-VERSION.dmg \
  --team-id YOUR_DEVELOPER_TEAM_ID
```

Developer ID signatures and an accepted notarization ticket are prerequisites
for the release gate. A separate fresh Mac install, launch, permission prompt,
pairing and remote interaction check remains required. Apple explains the
[distribution requirements](https://developer.apple.com/documentation/security/notarizing-macos-software-before-distribution).

## Offline regression gate

```bash
python3 scripts/test-macos-release.py
```

These fixtures replace all command execution. They exercise rejected signatures,
notarization errors, malformed results, failed stapling and Gatekeeper checks.
They never access a real keychain or certificate and do not upload anything.
Passing them proves helper behavior, not a machine-signed release.

On macOS, also run the disposable disk image fixtures:

```bash
python3 scripts/test-macos-dmg-contents.py
```

These create dummy DMGs and exercise real read-only mounts, matching/mismatched
app contents, missing bundles and corrupt images. They detach their mounts and
never sign, launch the dummy app, access credentials or upload to Apple. These
checks prove image inspection and cleanup; the actual publisher and fresh Mac
release gates remain separate.
