# Release candidate checklist

Qualify one identified package. A source test or subjective score is not a release
result. Scope the first release to the Arch/Omarchy x86_64 native host and the
viewer packages actually tested. Other platforms and protocols retain their limits.

## Identify and freeze

- [ ] Record source commit, canonical version, package filenames and SHA-256
  hashes. Verify the running host executable matches the chosen binary.
- [ ] Run `scripts/release-metadata.sh --check`. Bump the version before another
  release; do not overwrite a published artifact.
- [ ] Run focused tests for candidate changes, installer/updater safety checks
  and `make docs-check`. Retain commands, outcomes and artifact identity.
- [ ] Run the relevant [device and acceptance-gate checks](REPOSITORY_MAP.md#device-and-acceptance-gate-checks)
  against the candidate (for macOS, `scripts/test-awt-presentation.sh` on the
  packaged app). Record any check not run as `unknown`.
- [ ] Confirm CI actually ran. The current GitHub Actions billing block prevents
  jobs starting; resolve it and rerun before claiming CI acceptance.

## Qualify a staged Linux candidate locally

On a Linux build machine that matches the target architecture, pass the clean
checkout's full commit to `package-host --release-source`. This builds the host
from an isolated snapshot of that commit and packages its installer files.
Prepare the signed update manifest with `publish-update.py metadata` and keep
the archive and signed metadata together in private staging throughout acceptance.

Record each required scenario after exercising that archive. Use the schema below
and the SHA-256 hashes of the signed manifest and archive.

```json
{
  "schema": "lumina.release-acceptance/v1",
  "source_revision": "<full Git commit>",
  "manifest_sha256": "<SHA-256 of lumina-update.json>",
  "results": {
    "linux-x86_64": {
      "sha256": "<SHA-256 of the tested archive>",
      "fresh_install": "passed",
      "paired_viewer_video": "passed",
      "interrupted_update": "passed",
      "update_retry": "passed"
    }
  }
}
```

Verify the signing key and acceptance against the actual staged bytes immediately
before promotion. Promote the verified files from that directory.

```bash
python3 scripts/publish-update.py verify-candidate \
  --output release-assets --source "$ACCEPTED_COMMIT" --evidence acceptance.json
python3 scripts/publish-update.py verify-immutability
```

`verify-immutability` uses the existing GitHub CLI login and requires repository
administration read access. Once the candidate is public, verify the latest
release without a GitHub login. The public tag must resolve to the accepted
commit and the downloaded files must match the staged bytes.

```bash
python3 scripts/publish-update.py verify-published \
  --output release-assets --source "$ACCEPTED_COMMIT" --evidence acceptance.json
```

## Fresh installation and pairing

- [ ] Install the exact signed archive on a clean supported host without Rust.
  Verify signature, size/hash checks and safe extraction.
- [ ] Check missing input/capture permission guidance. Exercise the explicit
  input setup action and session refresh; confirm clicks and typing afterwards.
- [ ] Pair a new viewer, check identity, reconnect and revoke it. Confirm unpaired
  and revoked devices cannot control the host.
- [ ] Check a customized Omarchy menu through install, update and removal.
  Existing entries and comments must survive.
- [ ] Confirm fresh sharing uses the intended CPU H.264 profile; existing hosts
  retain their selected profile and identity.

## Daily-use journey

- [ ] Repeat on each advertised viewer: pairing → controls without video → video
  → typing → window/workspace actions → clipboard and file round trips.
- [ ] Check latest live typing: no suggestions/autocorrect, Backspace, Enter,
  paste, emoji, composition and representative Ctrl/Shift/Super shortcuts.
  Compilation is not physical Android/iOS input acceptance.
- [ ] Check precise clicks, hover, drag, scroll, cursor shape and local overlays.
  Input must not leak through dialogs or stay held after disconnect.
- [ ] Resize, rotate where applicable, background/resume, lock/unlock and sleep/wake.
  Interrupt the route, restore it and time recovery. No silently frozen picture,
  stuck input or duplicate transfer is acceptable.
- [ ] Complete sustained use and retain resource/frame/reconnect evidence.
  Prior short smokes do not establish the unverified full-duration result.
- [ ] Check keyboard navigation, touch targets, screen-reader labels, font scaling
  and reduced motion on the qualified packages.

## Update and recovery

- [ ] Authenticate an update, defer it during video/control-only/file sessions,
  then install after the last connection ends.
- [ ] Confirm certificate, trust store, wrapping key, grants and settings survive.
  Reject tampering/downgrades; exercise rollback and interrupted-update recovery.
- [ ] Run `verify-published` against the approved candidate after publication.
- [ ] For macOS, require Developer ID, notarization, final package verification
  and a real Sparkle update. Publishing stays gated until the owner supplies
  credentials; ad-hoc/local packaging is not this result.

## Publish the qualified scope

- [ ] Keep the repository private and Linux candidate in draft until the owner
  chooses public availability; that change is planned separately.
- [ ] Publish immutable Linux archives and signed metadata together. Preserve
  the previous macOS feed on later Linux-only releases.
- [ ] Make README, landing page and product docs agree about availability,
  supported platforms, permissions and limits. Remove claims without evidence.
- [ ] Include concise release notes, installation/update guidance and a support path.

Visibility, account billing and macOS distribution credentials are external gates.
See [Distribution](DISTRIBUTION.md), [release updates](updates.md) and
[capability evidence](CAPABILITY_EVIDENCE.md).
