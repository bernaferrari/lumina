# 005 Qualify and promote an exact release candidate

Planned at `6f7991d0`, November 17, 2026. P0 for public availability, large effort, medium technical risk. Depends on Plan 001 and successful checks for capabilities included in the candidate. Signing and visibility require owner approval.

The documented scope starts with an Omarchy x86_64 host and qualified native viewers. The current tag workflow builds and directly uploads a new package, while the checklist requires device tests against the exact signed package. The repository is private and only an unpublished draft is visible to the maintainer.

## Scope and current state

- `.github/workflows/release-host.yml` checks the changelog and that the SHA is on main. It builds the host with `linux-software-h264,linux-vaapi` and uses the release environment to sign and publish.
- `scripts/publish-update.py` packages the host and signs exact archive digests. `omarchy/install.sh` selects the published latest feed. `omarchy/update.py` verifies staged bytes and restores a binary on failure. Update recovery needs the integration coverage in REL-06 to REL-08 before qualification.
- Scope includes release workflow/scripts, installer/update contract, Android bundle verification, and the documented support matrix. Include macOS/iOS or other platforms when their signed artifacts and checks are part of the same approved release. Keep repository visibility, release publication and credential changes under maintainer control.

Compare workflow, package and updater anchors with `git diff 6f7991d0..HEAD -- .github/workflows/release-host.yml scripts omarchy docs app/android`. Version 0.1.1 is the audit baseline; use the current intended monotonic release version.

## Work

1. Produce a candidate from a clean SHA with passing local release checks. Stage bytes and signed metadata before publication. Record source SHA, toolchain, manifest, hash, architecture, feature set and SBOM, plus the exact signed Android AAB and store-delivered package identity when included. Expect `./scripts/release-metadata.sh --check`, `python3 scripts/check-release-version.py VERSION` and `CI=1 python3 scripts/test-workflows.py` to pass after dating the intended version.
2. Test full upgrade and installer paths in a disposable home, then on a clean Omarchy machine without Rust. Cover active-session deferral, rollback after failure at each integration step, process interruption recovery, permissions, pairing/revoke, an existing custom menu, and persistence of existing identity. Test previously installed version and fresh install separately.
3. Exercise the exact artifacts through the daily-use checks in `docs/RELEASE_CHECKLIST.md`. Record results by artifact hash. Android needs first pairing, portrait/landscape/IME/input, resume, files and PIN; Omarchy needs real clicks, hotplug, codecs, control-only, reconnect and sustained session evidence. Keep browser/TURN, RDP/VNC, iOS, and other platforms behind their own real-device/transport gates.
4. Promote the exact approved hashes using the maintainer-controlled release channel. Reject changed archives, missing acceptance evidence, a changed source SHA or absent signatures. Test the publisher's reject cases without creating a real tag or release. For Play, verify the AAB with the approved signing path, distribute to internal testing, and confirm both app version and JNI identities in delivered packages.
5. After authorized publication, check the anonymous install and update endpoints, manifest signature, archive hashes and newest stable selection. Align README, website, store listing, installer instructions and support contacts with what passed.

Ready when the accepted hashes match the public stable bytes and a normal fresh install and upgrade work against those bytes. Until approval and physical qualification, keep publication pending and record which check is outstanding.
