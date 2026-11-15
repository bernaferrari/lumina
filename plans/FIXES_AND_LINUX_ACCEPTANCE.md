# Review fixes and Linux acceptance

Requested November 8, 2026. Original findings: [project review](PROJECT_REVIEW_2026-11-08.md).

Source changes are implemented for the defects below. Hardware acceptance remains open. Do not close an item merely because compilation or a fixture passes. Keep failed observations here with the running host/viewer versions and the next fix.

## Finding ledger

| Finding | Implementation | Remaining acceptance |
| --- | --- | --- |
| R01 relay retries | Typed retry hint preserves transient relay retryability through session policy | Disconnect internet during relay connect; restore and verify automatic recovery; auth failures stay terminal |
| R02 endpoint selection | TCP probe removed; eligible candidates and pinned identity reach native session selection | Stale LAN address plus working tailnet; UDP open/TCP dropped; mismatch must fail closed |
| R03 successful history | Successful session owns history; attempted connections do not claim success | Fail to connect B after success A; reopen and verify A remains last successful |
| R04 PIN character mismatch | Setup normalizes decimal digits; editable unlock supports pasting existing Unicode PINs | Test ASCII, Arabic-Indic/fullwidth digits, paste, existing PIN and biometrics |
| R05 browser shortcuts | Focused remote owns typing; explicit viewer escape chord | Type punctuation, remote Save As, F11, held modifiers; verify release after local dialogs |
| R06 browser draft loss | Failed send retains draft and original session ownership | Disconnect before submit; verify retry cannot send to a different computer |
| O01 empty workspaces | Read Omarchy monitor block state, retain legacy adapter and live monitor fallback | All empty slots on two monitors; create/switch/move window; custom names |
| O02 layout selector | Optional layout metadata, permission-checked semantic action, explicit native selector | Tiling/Scrolling/Floating, change locally, reconnect, persistence and dock/titlebars |
| O03 monitor navigation | Monitor metadata and monitor-local next/previous navigation | Two monitors, different visible workspaces, negative origins, unplug/replug |
| O04 floating controls | Floating map inclusion; position/nudge, minimize/restore operations and origin metadata | Overlap/hit order, coordinates, resize, restore to original workspace, monitor scaling; see detailed checks below |
| O05 gesture conflict | Implicit lift over remote video removed; explicit Arrange remains; mouse excluded from lift recognizer | Long press/right-click/held mouse/text selection/pinch still work on phone/tablet |
| O06 theme route | Installed catalog selects Appearance or legacy Style route | Test current and previous Omarchy semantic theme action |
| U01 browser touch | Direct/Trackpad touch recognizer with scroll/right-click/zoom behavior | Real Android Chrome and iOS Safari, physical mouse on tablet, cancellations |
| U02 share errors | Persistent visible failure after teardown | Deny capture; unreachable relay; unsupported browser |
| U03 onboarding formats | Viewer/extension/install guidance uses secure invitations | Paste/open full invitation in extension and viewer; verify private fragment retained |
| U04 browser file resources | Bounded buffered fallback and writable streaming where available | Large/concurrent transfers, unsupported save API, cancel, tab memory |
| U05 clipboard feedback | Retained remote content with explicit Copy fallback | Deny permission, then copy by user action; text/image supported behavior |
| U06 hardware keys | Numpad and Insert coverage expanded | Numpad Enter/operators/digits, Num Lock, international layouts/IME |
| U07 Gliff flow | Saved route/draft and outcome-specific label | Rotate/recreate; save-only stays on saved list; secrets not restored |
| U08 TURN credential | Password masking and deliberate reveal | Verify masked by default, reveal/reset, keyboard/screen reader |
| U09 setup errors | Expanding error area | Multiline error and 200% font size; recovery action visible |
| U10 allowed computers | Explicit saved-computer picker | Add second saved computer while restricted; final-removal semantics |
| U11 chat | Follow latest only when at bottom; unread affordance | Long history, incoming while reading, failed send |
| U12 reduced motion | Persistent app override plus desktop OS adapters | Windows, GNOME, KDE, macOS, Android, iOS; Hyprland uses app override |
| V01 evidence gate | Schema 2 with source revision, time, binary hashes, raw evidence and required scenarios | Run gate with real artifacts; stale/mismatched artifacts must fail |
| V02 responsiveness/stability | Existing acceptance retained; runnable soak and exact evidence requirements | OPEN: physical input-to-photon and corrected eight-hour run. No speed or stability win claimed |
| V03 WAN testing | Health smoke honestly named; native authenticated stream soak entry point | OPEN: forced relay/TURN, renewal and off-site sustained media/input acceptance |

## Build and regressions when Linux returns

From repository root, before installing:

```sh
SKIP_MOBILE=1 ./scripts/build-rust.sh debug
cargo fmt --manifest-path rust/Cargo.toml --all --check
cargo test --manifest-path rust/Cargo.toml -p lumina-core --lib
cargo test --manifest-path rust/Cargo.toml -p lumina-host-agent --bin lumina-host-agent companion
cargo check --manifest-path rust/Cargo.toml -p lumina-host-agent
./gradlew :shared:connectivity:desktopTest :shared:engine:desktopTest :shared:ui:desktopTest -Plumina.nativeProfile=debug --max-workers=2
node --test app/web/test/*.test.mjs
node scripts/test-quality-evidence.mjs
```

The macOS Linux cross-check stopped before source checking because `x86_64-linux-gnu-gcc` was unavailable. A successful macOS host test does not validate Linux-only dispatcher bodies. Run the Linux check above first and fix any errors before installation.

Build current JNI/native bindings for the target before packaging a viewer. Do not bypass native identity checks to test a release claim.

## Omarchy 4.5 walkthrough

Record version, commit and running executable hash. Inspect metadata without copying pairing credentials into logs.

1. Start with two monitors, one scaled and one at a negative desktop origin. Give each an active workspace with one window and at least one unused slot. Verify all slots are represented and distinguishable.
2. Switch to unused slots, then move a window to one. Repeat on the second monitor. Next/previous must stay on the current monitor. Direct selection of the other monitor's workspace must be deliberate.
3. Select Tiling, Scrolling and Floating. Repeat the same desired selection and confirm it does not unexpectedly advance to another layout. Change layout locally with Super+L and confirm the viewer catches up. Also switch workspaces locally during a remote layout request; the explicit ID-targeted adapter must never silently change a different workspace. Verify saved mode, dock refresh and first-use titlebar reload as well.
4. Restart the host/viewer and log out/in. Confirm layout persistence, bar glyph, dock visibility and floating titlebars. Helpers have bounded execution; inspect any reported timeout rather than retrying blindly.
5. In Floating, use an external mouse to move by titlebar and resize borders, then use position/nudge and Arrange controls. Test text selection, stationary held button, drag out of video, blur and disconnect. No held button may remain down.
6. Open two overlapping floating windows. Check the map and remote input hit the visible window. Stacking information beyond focused-window ordering still needs compositor acceptance; if maps mislead, correct the model using authoritative stacking rather than guessing.
7. Minimize to dock, verify it appears as minimized in the picker, then restore. It must return to its original workspace. Repeat restore; it must not move a normal window. Check multiple minimized windows and closed/stale targets.
8. Test keyboard shortcuts, remote long-press right-click and pinch. Window arranging is now entered explicitly through Windows; ordinary app gestures must reach the remote.
9. Unplug/replug the secondary display while streaming. Verify monitor ownership, available slots, frame freshness, pointer mapping and selection recover together.
10. Repeat theme action on an older supported Omarchy installation to verify the Style fallback.

Record any failure with steps, expected/actual, host/viewer hashes and sanitized diagnostics. Fix it and repeat the affected scenario plus its neighboring input/recovery scenarios.

## Performance and sustained sessions

Use a moving 1080p60 fixture and paired identity directory as documented by the existing native acceptance test. Keep credentials private.

```sh
LUMINA_ACCEPTANCE_HOST='<host:port>' \
LUMINA_ACCEPTANCE_IDENTITY_DIR='<private identity directory>' \
LUMINA_ACCEPTANCE_SOAK_SECONDS=28800 \
./scripts/native-session-soak.sh
```

This runs authenticated native QUIC video/metadata acceptance and rejects a skipped JUnit run. It does not certify physical presentation or a forced relay path.

Separately run eight hours with typing/clicking, audio, catalog refresh and file transfers. Record physical input-to-photon p50/p95/p99, frame freshness, CPU/GPU/RSS/threads, client temperatures/battery and host reset logs. Keep independent observation so metric collection cannot stall the event loop being measured. Investigate the existing 125ms tail failures; do not change thresholds to turn them green.

For WAN acceptance, force the actual off-site route, verify it, cross TURN credential renewal, interrupt Wi-Fi/internet, sleep/wake and switch displays. Continuously verify fresh frames and input acknowledgements. Relay `/health` polling is only an infrastructure smoke check.

Compare Lumina, RustDesk and Chrome Remote Desktop using fresh-user defaults for setup, then equivalent delivered quality for performance. Record versions, route and raw measurements. Do not compare differently defined in-app latency counters.

## Local verification log

Fill this section with actual results from this implementation run and later Linux acceptance. Leave unexecuted checks unchecked.

- [x] Rust core tests: 219 passed, one existing ignored test.
- [x] macOS host companion tests after model changes: 122 passed. Full host suite: 454 passed serially. One 40ms grace test initially failed under parallel load, then passed alone and in the full serial run.
- [x] Numbered-layout target validation tests passed, including rejection of negative/relative selectors and unsupported modes.
- [x] Scoped changed-code Kotlin lint passed. The Gliff engine retains its existing formatting debt; its sole change is the required common-code Volatile import.
- [x] Rust core/host Clippy passed with warnings denied. TLS classification regressions: five passed.
- [x] Quality evidence validator regression passed locally; native soak runner skip/success/failure guards passed.
- [x] Focused Kotlin resolver, relay error, wire compatibility, reconnect and fallback policy tests passed.
- [x] Browser suite: 241 passed.
- [x] Repository and website documentation checks passed.
- [x] Fresh debug viewer native library and matching Kotlin bindings built.
- [x] Android and iOS simulator shared UI compilation passed on the latest source.
- [x] Full desktop UI rerun: 1,255 tests, zero failures/errors, one skipped. Latest monitor-label presentation and numbered-workspace guard are additionally covered by final mobile compilation. The skipped test requires a physical stream-performance host.
- Initial full UI run exposed a stale history expectation, now corrected, and one received-export cleanup failure. The cancellation/history/Close isolated rerun passed; no cleanup timeout or production guard was weakened. Keep this observation if later cancellation checks fail again.
- [ ] Linux-only host source compiled on Linux.
- [ ] Omarchy 4.5 physical walkthrough completed.
- [ ] Forced-relay/TURN sustained acceptance completed.
- [ ] Corrected eight-hour loaded acceptance passed.
- [ ] Physical input-to-photon and competitor trials completed.

## Follow-up review acceptance

- [ ] Force WebRTC relay on a paired Linux host and confirm high-motion video
  continues through a keyframe larger than 64 KiB. Verify the first picture,
  display switching and keyframe recovery after a network interruption.
- [ ] In an active Android session, attach and detach a Bluetooth keyboard and
  mouse, switch dark mode, and change the system font size, display size and
  language. Verify the session stays connected and picks up the new UI configuration.
- [ ] Set a short display timeout on Android and iOS. Leave a remote session
  idle past that timeout, then disconnect and check that normal sleep resumes.
- [ ] On Android and iOS, save a verified SSH fingerprint on a VNC profile
  and an RDP profile. Confirm tunneled VNC and SFTP on both profiles, including
  after an app restart. Repeat with the pin empty and with a different pin.
  Both should stop before SSH sign-in and show the reported fingerprint.
- [ ] On desktop, open VNC over SSH using a direct `known_hosts` entry from
  a file that also has a certificate-authority entry. Mark the server key
  revoked and confirm the connection stops even with a matching profile pin.
  See [SSH setup](../docs/SECURITY.md#ssh-server-verification).
- [ ] Connect to a VNC server using ZRLE and another using Tight. Verify moving
  video across multiple updates, cursor shape and reconnect. Confirm a profile
  that requires TLS stops when the server offers only plaintext.

## November 14 follow-up on Linux

Use the same host and viewer revisions for each run. Record the protocol,
transport and codec with the result.

- [ ] Start an RDP session against a desktop that sends one picture and then
  sits idle. Confirm the first picture appears and clipboard-only traffic
  does not trigger another video update. Repeat with sustained screen motion
  and record p95 input-to-photon at 1080p and 4K.
- [ ] Connect to VNC by hostname, including a name whose first address is
  unreachable. Confirm the viewer opens a single protocol connection on a
  healthy route. In a static session move the cursor, change its shape, and
  resize the remote desktop. Repeat with sustained video at 1080p and 4K.
  Record viewer CPU, allocations, video frame age and p95 input-to-photon.
- [ ] Add slow, offline and untrusted SSH sidecars to working RDP and VNC
  profiles. Confirm the first picture is unaffected, the Files panel reports
  the SSH error, and reconnecting retires the prior clipboard worker. Use a
  VNC server on another address reachable only through the SSH jump host.
- [ ] Verify a VeNCrypt server certificate independently, save its SHA-256
  fingerprint, restart the viewer, and connect. Repeat with the pin empty
  and after rotating the server certificate. VNC sign-in must wait for a
  verified match.
- [ ] Cause a recoverable encoder failure while a viewer is active. Confirm
  the next encoder begins with a fresh keyframe and video resumes within the
  same authenticated session. Repeat across resize and source changes.
- [ ] Run software AV1 on the same 1080p and 4K streams with the previous and
  current decoder. Compare first presented frame, sustained throughput and
  p95 frame age. Retain a frame through succeeding updates and verify its
  pixels stay unchanged while reusable buffers circulate.
- [ ] Measure Linux VAAPI RGB conversion, the FFmpeg plane copy and GPU
  upload on the same capture. Repeat with native NV12 capture if available.
  Validate geometry changes, color and frame pacing before considering GPU
  surface import.
- [ ] After a cold Omarchy login, switch a workspace with windows to Floating
  and verify placement, focus-on-click, the dock and draggable title bars
  with a physical mouse. Return to Tiling and Scrolling. Repeat on an empty
  workspace and a secondary display, then restart and verify persistence.
  If the plugin or shell refresh fails, record the partial-success message
  and inspect the actual workspace before retrying.
- [ ] Switch monitors from both browser relay and gateway sessions. Confirm
  a successful request changes the picker only after the host accepts it.
  For a display removed during selection, confirm the picker keeps the last
  confirmed display and shows an error. Verify the next frame and pointer
  mapping match the new monitor.
- [ ] List a folder with 4,097 entries, then one near the 10,000-entry or
  byte limit, over direct QUIC and WebRTC. Verify the bounded result loads
  and a failed listing reports an error immediately.
- [ ] Restart a relay with an active signaled viewer and an abandoned
  unsignaled attempt. Confirm the active session can still authenticate and
  the unsignaled attempt is evicted. On a relay with open registration
  disabled, enroll a browser with SSO and with an administrator token.
  Confirm screen capture begins only after enrollment succeeds.
- [ ] For a local service that responds after receiving EOF, close the
  viewer's tunnel write side and read the complete reply. Under several
  active sessions, revoke one device in the trust store and measure the
  time to end its session while checking the other streams for stalls.
- [ ] Exercise View only, Full control and Full control + files through the
  native and Omarchy approval prompts. Verify their resulting access, then
  close and reopen the host-sharing UI several times and check that hidden
  screens are no longer collecting host state.

## November 14 device and browser checks

- [ ] Import a private key using the Android and iOS document pickers. Test
  password-encrypted and unencrypted keys, canceling the picker, canceling
  the editor, restarting the app, replacing the key and removing the
  profile. Test SSH sidecars on both protocols and VNC through a jump host.
  Confirm the imported copy is private, excluded from backups and removed
  after the last profile reference is gone.
- [ ] Rename a saved SSH profile and confirm its credentials remain
  available. Change the server, port or username with the password left
  blank. Confirm the old password is retired and the UI allows re-entry.
- [ ] On Android Chrome and iPad Safari, test a horizontal two-finger scroll,
  a pinch, trackpad after toolbar focus, and touch cancellation. In a
  browser session with multiple collaborators verify cursor marker reuse and
  compare frame pacing with an empty overlay.
- [ ] Open a gateway link from a cold viewer and the extension. Confirm
  the destination first, and verify recents update only after the gateway
  connects. Open an invitation with the extension and verify its credentials
  stay in the fragment. Disconnect and retry during a stalled relay request.
- [ ] Run the packaged iOS viewer through the physical SSH and VNC checks.
  The device and simulator slices and their generated bindings passed the
  local artifact check.
- [ ] Run the packaged Android viewer through the physical SSH and VNC checks.
  The arm64 and x86_64 JNI slices passed the local native identity check and
  the app manifest built against those slices.

## Competitive baseline

On the same host, viewer and network, compare Lumina, Chrome Remote Desktop
and RustDesk at the same delivered resolution and comparable image quality.
Record time to the first presented frame, p50 and p95 physical input-to-photon,
recovery after a brief network interruption, and CPU and battery on an idle
desktop. Keep decoded-frame timings alongside the presentation recordings so
codec delays can be distinguished from renderer delays.
