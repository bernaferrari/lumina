# Native CPU streaming engine

Lumina can capture, encode, transport, decode, and inject input independently
of Sunshine. The Linux CPU host uses compositor-provided shared memory and
source-built OpenH264. The Mac client can decode its H.264 access units through
VideoToolbox and retain pixel buffers for direct presentation.

This document records bounded implementation and live-test evidence. Qualify a
specific package with the [release checklist](RELEASE_CHECKLIST.md); short
smokes do not establish sustained-use acceptance or a matched Sunshine comparison.

## Desktop dogfood, 2026-10-13

A Mac viewer was paired through the production UI after checking the current
host fingerprint. An isolated Omarchy host used the same pinned identity and
authorized grant, explicit CPU H.264, and a disposable graphical input fixture.
The test process held no `/dev/dri` descriptors. Production sharing, Sunshine,
and compositor configuration were not changed.

The native runtime was built from `94828eb5`; the isolated host binary SHA-256
was `207518d5095c1dc2aaaa11c15c01e06f8e1cc90b5f46dd83522f6c883bcd8840`.
`NativeVisualInputAcceptanceTest` ran six inputs on each of two connections:
four clicks, four key presses, and four scrolls. Every input was acknowledged
in decoded counter pixels. The seven test cases passed with none skipped.
After a seven-second video pause, a fresh decoded frame arrived in 197 ms.

| Measured operation | Samples | Median | Maximum |
| --- | ---: | ---: | ---: |
| Click to decoded acknowledgment | 4 | 77 ms | 175 ms |
| Key to decoded acknowledgment | 4 | 55 ms | 92 ms |
| Scroll to decoded acknowledgment | 4 | 46 ms | 52 ms |
| Desktop metadata round trip | 12 | 126 ms | 348 ms |

Input timings include native send and pixel readback, not physical display
scanout. The mostly static fixture is not a motion/FPS benchmark. Separately,
Compose pointer clicks and its on-screen arrow key reached the fixture. This
run does not qualify physical phone typing, foreground hardware shortcuts,
unreliable-network recovery, or the full-duration gate.

The subsequent `90cf3560` viewer and updated isolated CPU host
(`1d7ee88e28c1e36078de0005cac8f3e18e910dc5901c40953bd81efab9cf80a9`)
passed both `NativeFileTransferAcceptanceTest` cases. A 512 KiB upload/download
round trip had confirmed completion and matching SHA-256 hashes; its receipt
was still readable after disconnect. An intentionally invalid credential was
rejected as `AuthFailed`, with no connected session. Only a disposable remote
directory was used. This is a bounded transfer/authentication check, not a
large-file interruption or updater acceptance result.

## Native route fallback

After native QUIC authentication completes, the viewer reports the connected
peer from its own session handle. Connection diagnostics replace the requested
address with this endpoint; they never report a failed candidate as the active
connection. Private network and Tailscale addresses determine the displayed
route family, while explicit WireGuard/relay policy is retained. A Tailscale IP
does not prove whether Tailscale itself used a direct or relayed path. Failed,
connecting, replaced, and closed sessions do not expose a connected endpoint.

A paired native QUIC session can retain a nearby mDNS address and its saved
endpoint when LAN routing is allowed. The nearby hint must have the same host
ID; matching a display name is insufficient. Explicit Tailscale preferences
exclude LAN hints. These addresses are routing hints, not proof of identity.
Every native attempt verifies the same pinned DER certificate; the winning
connection still performs the normal credential-authenticated handshake.

On macOS the client browses through the system Bonjour API and cache; other
platforms use the native multicast backend. Both stop their browse operations
when the scan completes. System discovery failures are reported as failures,
not successful empty scans.

The client races at most four QUIC candidates under one connection deadline.
A silent first address cannot consume the reconnect budget before a working
address is tried. Losing attempts are cancelled when a winner is selected or
the session is cancelled. The saved endpoint remains a fallback. VNC, RDP,
relay and unpaired sessions do not receive native routing hints.

The CPU installer keeps nearby advertisement off by default. Pass `--nearby`
to advertise the retained certificate identity and interface addresses on the
local network. Authentication, CPU isolation and firewall rules are unchanged.
The client retains up to three native IPv4 interface hints separately from its
one-row-per-computer list, with the saved endpoint reserved as a fourth fallback.
Native advertisements also carry bounded numeric IPv4 hints in TXT metadata,
so Ethernet can be found through Wi-Fi and IPv6-first DNS resolution does not
hide an IPv4 listener. Wildcard LAN hints exclude CGNAT/Tailscale addresses;
explicit listener bindings are preserved. These are not new credentials or
grants. Hints expire after 60 seconds and are cleared by an unsuccessful native scan;
they never turn a discovery sighting into authenticated reachability.
The generic TCP discovery probe is not evidence that a native UDP listener is
usable. Check the actual authenticated native connection and scoped firewall
rule when diagnosing LAN access.

## Build and launch on Linux

The build requires the repository's Linux capture/codec dependencies, a C++17
compiler, and NASM for OpenH264 assembly. From the repository root:

```bash
./scripts/build-native-cpu-host.sh
```

The script stages the host and its mandatory CPU launcher in
`build/native-cpu`. The launcher requires Landlock ABI 5 or newer, closes
inherited file descriptors, and verifies denial of every existing DRM device
before launching the host. It retains access to ordinary devices such as
`/dev/uinput`, audio, and shared memory. Unsupported kernels fail closed.

For another computer, Linux `./scripts/package-desktop.sh` also creates
`dist/lumina-native-cpu-linux-ARCH-VERSION.tar.gz`. Its extracted directory
contains `bin`, the standalone installer, `install.sh`, canonical release metadata
and a payload hash manifest; no checkout or Rust toolchain is needed there.
The installer checks both payload hashes before executing them, then performs
the same version, isolated CPU encoder and service health checks as a source
installation. The hashes detect mixed or altered files; they do not authenticate
a publisher or replace signed distribution.

For a fresh first installation from the extracted bundle, replace `omarchy`
with this computer's LAN or Tailscale IP/hostname:

```bash
./install.sh --pairing-address omarchy:4434 --viewer-name "My Mac" --nearby --cursor-mode local --dry-run
./install.sh --pairing-address omarchy:4434 --viewer-name "My Mac" --nearby --cursor-mode local
# On a retained installation, omit pairing options:
./install.sh --nearby --cursor-mode local
./install.sh --verify-running
```

Include the desired optional audio/app-launch flags on each install or update.
First pairing grants screen view/control, clipboard and file transfer;
`--allow-app-launch` explicitly adds opening installed applications. System,
theme and power capabilities are not granted by this installer. Preview reports
these permissions without creating identity or device trust.

The host creates an independently revocable per-device credential inside the
mandatory CPU launcher. The installer publishes a 0600 invitation only after
the actual service PID passes startup checks, and prints its private path and
certificate fingerprint. Transfer the file privately, paste its invitation in
Lumina's **Add computer**, and review identity/permissions before confirming.
Neither the invitation nor credential is printed to logs. `--pairing-output`
can select a new file in a private folder; existing files are never replaced.

First pairing refuses any retained identity/trust or existing managed sharing
service. Update such an installation without pairing options. A failed fresh
enrollment or startup removes only the authority created by that attempt;
retained setup is never regenerated. The bundle does not open firewall access
automatically. Additional-device enrollment/revocation use the native host
management commands.

For source-built binaries, the same first-pairing command is:

```bash
./scripts/setup-native-cpu.py --source-dir build/native-cpu \
  --pairing-address omarchy:4434 --viewer-name "My Mac" --nearby --cursor-mode local
```

Every installed service requires independent device pairing, including a
loopback-only service. Fresh setup requires `--pairing-address`. Updating a
retained setup preserves its identity and trust without creating grants. Old
shared-password files remain on disk for inspection and rollback, but cannot
authenticate. An empty or legacy-only trust store needs a new device invitation.

To create an invitation using the retained installed identity, choose a new
device ID/output filename and replace `omarchy` with this computer's LAN or
Tailscale address:

```bash
umask 077
LUMINA_STATE="${XDG_DATA_HOME:-$HOME/.local/share}/lumina/native-cpu/state"
mkdir -p "$LUMINA_STATE/invitations"
build/native-cpu/lumina-cpu-launch build/native-cpu/lumina-host-agent \
  --require-pairing \
  --identity-dir "$LUMINA_STATE/identity" --trust-store "$LUMINA_STATE/trust.json" \
  --pairing-device-id my-mac --pairing-device-name "My Mac" \
  --advertise-address omarchy:4434 --export-pairing "$LUMINA_STATE/invitations/my-mac.txt" \
  --no-nearby --on-disconnect none
```

From an extracted bundle, use `./bin/lumina-cpu-launch ./bin/lumina-host-agent`
instead. Transfer the resulting private invitation and review its identity and
permissions in Lumina. Add `--allow-app-launch` only when the running service
also enables app launching. This command enrolls a new device using the existing
certificate; it does not restart sharing or reset the host identity.

`--dry-run` previews the destination without changing the service. The installer
checks the release version and launcher, validates the systemd unit, then
requires readiness from the actual service PID. Startup failure restores the
previous unit and its activation state. Updates retain identity, credentials,
and device trust. It installs `lumina-native-cpu.service`, using port 4434 and
1080p/60 at 12 Mbps. Audio requires `/usr/bin/pactl` and `/usr/bin/parec`.

### Standalone enrollment acceptance, 2026-10-04

The Linux x86_64 candidate `candidate-133a56de3de9-79c0f8c8bacaca35` built
the CPU host and mandatory launcher from a fingerprinted source snapshot.
The real launcher denied DRM access, and the version and synthetic H.264
encoder probes passed before producing the standalone archive.

One first installation and one update from the extracted archive passed
using the real installer/exporter, a uniquely named test service, private XDG
roots and a loopback-only listener. The harness changed only the installer's
service name and destination paths. First enrollment created one independent
device with exactly `view`, `input`, `clipboard` and `file_transfer`; its
invitation, certificate and trust binding matched, with 0700 directories and
0600 authority files. No invitation or credential was printed. All five
retained authority files stayed byte-identical through the same-bundle update,
and the running executable matched the archived payload.

The temporary service and authority were removed, and its Cargo target was
cleaned after saving the public archive. Production service PID, restart count,
executable and authority hashes, and the compositor PID remained unchanged.
This proves isolated startup, enrollment and update behavior; it does not
establish normal production installation, a new binary upgrade, signing or
authenticated video acceptance. Video remained `initializing` without a viewer.

### Local-network firewall access

The native host uses UDP port 4434. Existing Sunshine firewall rules do not
permit this port, and a successful Tailscale connection does not prove that a
direct LAN connection is permitted. An active firewall can block the native
connection even when the service is listening.

On a Linux host using UFW, preview and then allow one intended LAN client:

```bash
python3 scripts/setup-native-cpu.py --configure-lan-from 192.168.0.209 \
  --bind 192.168.0.169:4434 --dry-run
sudo python3 scripts/setup-native-cpu.py --configure-lan-from 192.168.0.209 \
  --bind 192.168.0.169:4434
```

Replace both addresses with the client's and host's LAN addresses. This
firewall-only command permits one private numeric client address and one UDP
port. It retains existing rules and the firewall's activation state. It does
not install a service or change identity and pairing state. Run service
installation as your desktop account; use `sudo` only for firewall setup.
For another firewall, configure the equivalent scoped rule yourself. Every
connection still requires certificate verification and authentication.

For a desktop viewer, add `--cursor-mode local` to the installer or foreground
host command. Hyprland screencopy then omits the cursor from the video; the
viewer retains its immediate OS pointer and sends absolute positions. This
removes the delayed duplicate cursor without changing the physical Linux
mouse's acceleration or sensitivity. ScreenCaptureKit honors the same setting.
The default `embedded` mode retains existing capture behavior where the backend
can include a cursor, which is useful for touch and watch-only viewers.

This setting applies to the host's shared video, not to one viewer. Local mode
does not yet send host cursor shapes or positions separately: the local arrow
does not change into Linux's text/resize cursor, and another person's movement
on the host is not shown. Changes to windows and hover states still incur video
latency. Use `embedded` when those host-pointer details are needed.

The installer keeps Sunshine and the companion service independent. Listening
readiness does not establish video readiness: an authenticated viewer must
receive real encoded frames. The published `sharing.json` distinguishes
initializing, ready, and failed video states. Use `--uninstall` to remove the
native service and binaries while retaining private pairing state.

Launch through `lumina-cpu-launch`; the example uses the retained installed
identity and independently paired devices:

```bash
build/native-cpu/lumina-cpu-launch build/native-cpu/lumina-host-agent \
  --bind 0.0.0.0:4434 --no-nearby \
  --codec h264 --fps 30 --max-width 1280 --max-height 720 \
  --bitrate-kbps 2000 \
  --identity-dir "$LUMINA_STATE/identity" \
  --trust-store "$LUMINA_STATE/trust.json" --require-pairing \
  --on-disconnect none
```

Keep identity and credential files private. A viewer must verify the host
certificate and authenticate; do not bypass certificate checks or copy a
credential into logs. Allow the test port only from the intended client or
tailnet. Stop the test host when the trial ends.

The initial profile is SDR BT.709 at 720p/30. The software encoder validates
dimensions and frame storage before entering native code, preserves capture
timestamps, emits Annex B H.264, and supports forced independently decodable
IDR recovery frames. Wide color is explicitly rejected by this encoder until
the legacy color path and metadata have been corrected.

## Evidence and measurement

October 2, 2026, Omarchy → Mac, isolated authenticated native session:

| Measurement | Result |
| --- | --- |
| CPU shared-memory capture, 90 frames at 1920×1080 | 16.50 ms median, 16.99 ms p95 |
| CPU resize at 720p, same development-profile probe | 55.01 → 9.98 ms median |
| VP9 decode plus CPU RGBA, 720p | 50.50 ms median |
| H.264 retained VideoToolbox buffer, 720p | 1.56 ms median, 2.78 ms p95 |
| H.264 first decoded frame over Tailscale | 203 ms |
| 30-second H.264 pointer workload | 799 decoded frames, 26.53 fps, zero 5-second silent intervals |
| Three-minute 720p native session, 16 ms pointer workload | 5,055 decoded frames, 28.07 fps, zero 5-second silent intervals |
| 1080p configured at 60 fps, 30 seconds over Tailscale | 895 decoded frames, 29.77 fps; decode 2.66 ms median, zero silent intervals |
| Bounded capture/encode overlap, 20-second pointer workload | 971 decoded frames, 48.36 fps |
| Overlap plus removal of ignored motion analysis, 30 seconds | 1,675 decoded frames, 55.72 fps |
| Accumulated producer cadence, 60-second animated CPU fixture | 3,564 decoded frames, 59.40 fps; decode 2.26 ms median; zero 5-second silent intervals |
| Same animated source, 180-second native session | 10,544 decoded frames, 58.58 fps; decode 1.87 ms median, 2.38 ms p95; zero 5-second silent intervals |
| Viewer-requested 720p/30 at 2 Mbps, 30-second animation | 896 decoded frames, 29.70 fps; 1.69 Mbps payload; zero 5-second silent intervals |
| Actual speaker monitor → Opus → authenticated Mac decoder, 15 seconds | 753 stereo frames; synthetic tone decoded; 48 kHz, 20 ms records |
| Installed native service, fresh audio session, 3 seconds | 141 stereo records; first audio after video-stream acceptance in 187 ms |
| Native video pause/resume, three-second phases | No audio after pause grace; 149 stereo records after resuming |
| Direct native media acknowledgment over Tailscale | Pause 3.86 ms; resume 4.34 ms; actual speaker-monitor process stopped during pause |
| Current installed native host keyboard | F24 press/release independently observed on its own kernel virtual input device |
| Production Kotlin → UniFFI → native host, 40-second acceptance | 720p frame received; stereo audio enabled, paused and resumed; keyboard press/release independently confirmed before and after the original 30-second control expiry |
| Two actual Kotlin clients, one control owner | Competing viewer can read snapshots; input is denied with recovery guidance; disconnect transfers control without reconnecting the second viewer |

The initial pointer workload sent changes every 33 ms; identical captures are
intentionally skipped on a static desktop. These are capture and decoded
cadence measurements, not end-to-end display/input latency or visual
acceptance. The VP9 and H.264 decode results measure different client paths;
they do not establish superiority over Sunshine. The original synchronous
pipeline delivered about 30 fps: capture, analysis, and encoding took about
18, 7.5, and 7.8 ms respectively. The current bounded producer overlaps capture
with encoding, replaces stale pending frames, and drops capture debt after a
stall. Its accumulated timer avoids drifting against compositor refresh.
Motion analysis runs only for encoders that consume its result; exact dirty
pixel detection still preserves cursor and text changes.

A pointer-only 180-second run averaged 44.91 fps; visible cursor changes and
intentional static-frame skipping make this different from an animated-source
test. An early animated soak included the fixture becoming static before the
measurement ended, so its silence counter cannot establish a transport stall.
The fixture must outlive the full measurement. Report those conditions rather
than presenting short-run cadence as universal performance.

`capture_probe` measures bounded capture; `capture_encode_probe` reports encoder
pipeline stage times; `native_video_bakeoff` reports real encrypted session cadence,
startup, decoder time, and lease-owned pointer input. Its `--zero-copy` mode
requires a hardware decoder and avoids the CPU RGBA conversion. The isolated
kernel input fixture reads only the test host's virtual input device and
verifies harmless F24 press/release.

`native_video_bakeoff --profile 720p30` requests 720p/30 at 2 Mbps through the same
leased control message used by real viewers; `1080p60` requests 12 Mbps. The
explicit `--frame-out /private/path.png` option saves one decoded frame for
visual inspection, creates it with private permissions, and refuses overwrite.
Normal probes do not save desktop pixels. `audio_probe` validates actual Opus
decoding, format, timestamps and cadence without recording audio; its
`--exercise-pause` option checks audio suppression and recovery with video
intent. The synthetic speaker fixture generates a quiet tone without recording.

The opt-in `NativeHostAcceptanceTest` uses the production Kotlin engine and
native session handles. Configure an isolated host with input permission and
speaker audio, and a private external directory containing its verified
`cert.der` and `credential`. It sends Escape, moves the pointer, and sends
harmless F24 press/release; run it against the test desktop only:

```bash
LUMINA_NATIVE_PROFILE=debug \
LUMINA_ACCEPTANCE_HOST=host:4434 \
LUMINA_ACCEPTANCE_IDENTITY_DIR=/private/native-test-identity \
./gradlew :shared:engine:desktopTest --tests '*NativeHostAcceptanceTest'
```

Without these explicit environment variables the live tests are skipped.
The Kotlin test verifies media delivery and control responses; the keyboard
claim above additionally uses an independent observer of the test host's
virtual Linux input device. Neither test proves actual Compose presentation
or physical client audio playback. A static desktop intentionally emits few
video frames; subscribe before connection instead of treating unchanged
pixels as a transport failure.

### Visual input and reconnect acceptance

`scripts/fixtures/native-visual-input.py` is a disposable fullscreen GTK4
application for a dedicated, unlocked test desktop. It acknowledges mouse
buttons, keys and scrolling with colored counters in the captured picture.
It exits after ten minutes; stop its transient service when testing ends.
Start only one instance, confirm it is ready before starting the test, and
keep it running for the entire measurement. Set `LUMINA_VISUAL_ANIMATE=1`
on the fixture to exercise continuous video.

```bash
LUMINA_NATIVE_PROFILE=debug \
LUMINA_ACCEPTANCE_HOST=host:4434 \
LUMINA_ACCEPTANCE_IDENTITY_DIR=/private/native-test-identity \
LUMINA_ACCEPTANCE_VISUAL_INPUT=1 \
LUMINA_ACCEPTANCE_ANIMATED_VIDEO=1 \
LUMINA_ACCEPTANCE_FIXED_POINTER=1 \
./gradlew :shared:engine:desktopTest \
  --tests '*NativeVisualInputAcceptanceTest' --rerun --max-workers=2
```

The test sends 45 interactions on each of two connections, including left,
right and middle clicks, Ctrl+A, and horizontal and vertical scrolling. It
checks the fixture owns unlocked desktop focus before each input and waits
for the corresponding counter in decoded native pixels. The fixed pointer
option also exercises the first click at an unchanged cursor position.
`LUMINA_ACCEPTANCE_ITERATIONS` can shorten a diagnostic run to 1–100 inputs
per connection. The animation flag requires sufficient decoded frames; use
it only with the animated fixture.

Reported input timing starts at client input submission and ends at the first
matching decoded frame, including native pixel read cost, on one client
monotonic clock. Desktop metadata roundtrips are reported separately. This
does not measure Compose presentation, physical display latency, drag behavior,
or another remote desktop product. Observe host memory and restart counts
alongside the test before making a sustained stability claim.

For boundary diagnosis, additionally set `LUMINA_ACCEPTANCE_INPUT_TIMELINE=1`.
The `native_input_timeline` JSON records identify connection, input index,
category and expected counter. They retain snapshot, mouse move, each measured
send, catalog/icon load and acknowledgement times on the **viewer monotonic
clock**. The acknowledged `sourceTimestampUs` comes from the retained pixels
whose counter matched; `noticeTimestampUs` separately preserves the consumed
frame notice. Native copies can return newer pixels than that notice. The
pixel-read duration covers that same copy. Partial sends and failures are retained;
the existing input budget and both full interaction sequences are unchanged.
`native_input_stage` records include mouse-move completion, including failure,
so initial control acquisition can be distinguished from the measured button
or key batch. These diagnostic records add observer overhead; they do not
exclude any slow sample.

The GTK fixture emits category/counter records with host monotonic and UNIX
wall timestamps, without raw keys, text or coordinates. `draw_complete` is
emitted once per changed drawn counter, after its Cairo drawing commands; it
does not establish surface commit, compositor display or physical scanout.
Several events can precede one drawing, so intermediate counters may have no
draw record. On Omarchy's active WLR capture backend, source timestamps are host
UNIX microseconds recorded after screenshot capture and RGBA conversion. Match
the exact counter before comparing same-host event, draw and capture timestamps.
The copied frame is the first viewer-observed match, not proof of the first
changed host capture; earlier matching frames may have been delayed or dropped.
Reports from the former notice-only copy API cannot establish this association.

`native_input_clock` brackets viewer wall-clock reads with monotonic timestamps;
GTK brackets its own wall-clock reads similarly. These local anchors do not
establish cross-device synchronization or network clock-error bounds. Wall-clock
steps must be checked, and precise one-way transport latency must not be inferred
from subtracting the two computers' clocks. This timeline does not replace
Compose presentation or physical display measurements.

VideoToolbox must preserve the captured epoch microseconds through decoding.
`scripts/test-native-decoder-resize.sh` exercises the actual RGBA and zero-copy
callbacks with epoch, other-timescale and invalid/range cases. A wrapped or
otherwise invalid decoded source timestamp cannot support draw-to-capture
attribution, even when the visual acknowledgement and its local timings are valid.

### CPU/GPU encoder comparison

The host accepts `--encoder auto|cpu|gpu`. `auto` uses a hardware encoder when
available and falls back to software for the same codec if initialization fails.
`cpu` excludes hardware; `gpu` rejects a software backend instead of silently
mislabeling it. The CPU installer still uses its mandatory DRM-denying launcher.
Selecting an encoder does not change Linux capture: these trials use compositor
shared memory, not DMA-BUF GPU capture.

Matched single-capture Omarchy probes on October 2 used 900 frames at
1920×1080, 60 fps and 12 Mbps. Each probe encoded every captured frame of the
same static desktop. Reusing VA-API color-conversion buffers gave:

| Encoder | Median encode | p95 encode | Encoded video payload, about 15 seconds |
| --- | --- | --- | --- |
| CPU OpenH264 | 8.06 ms | 8.78 ms | 1.09 MB |
| GPU VA-API H.264 | 6.44 ms | 6.86 ms | 9.80 MB |
| GPU VA-API HEVC | 8.05 ms | 8.57 ms | 7.16 MB |

H.264 GPU encoding improved from 6.82 ms before buffer reuse. The gain applies
to the encoder stage, not end-to-end latency. Payload sizes do not establish
equal visual quality; compositor capture and queue timing remain separate costs.

In a native session, Tools → Performance comparison runs
one second of warmup and five seconds of measurement for each advertised mode.
It keeps resolution, fps and bitrate unchanged, waits for an actual encoded
frame from the new encoder generation, and measures host cumulative counters.
A small temporary strip animates in streamed pixels so a static desktop can be
tested without manipulating Linux windows. It never changes the physical
desktop and stops automatically after 30 seconds if cleanup fails. Cancellation
and completion restore the original mode before results offer an explicit
choice. Results are encoded fps, mean encoder time and video payload; they
exclude audio, transport overhead, retransmission and display latency. Only
modes available under the host's build and launch policy appear.

The performance read and encoder/activity acknowledgements use runtime-only
responses. They do not assemble compositor state, menus or icons, and do not
replace the client's desktop snapshot or its revision token. On the actual
Kotlin → UniFFI → Omarchy path, the previous full-snapshot response caused a
false five-second restore timeout even though the host had restored the mode.
With the runtime response, both modes and restoration completed in a 15.48-second
acceptance run including connection setup and concurrent two-second desktop
refreshes; 437 actual decoded frames arrived. CPU mean encoding was 8.57 ms/frame
and GPU H.264 6.62 ms/frame. These are encoder costs, not input/display latency.

Desktop refreshes and semantic command replies acknowledge a content revision for the theme, menus, keybinds,
shortcuts and capabilities. The host still reconciles the complete authoritative
desktop before deciding whether those catalog sections have changed. An exact
acknowledgement lets it omit only those sections from the response. The client
restores them from the complete snapshot captured for that request, retaining
the new windows, workspaces, lock state, media, notifications and control tokens.
Catalog revisions include icon content; changed catalogs are sent in full.
Connection changes discard the cache, and a missing or mismatched catalog fails
instead of publishing an empty menu. Unacknowledged requests retain full
responses; performance-only responses retain their separate contract.

The optional `known_catalog_revision` request field is independent of semantic
targets, authority tokens, notification consent and mutation identity. The host
stores complete mutation responses for replay, then projects only the outgoing
copy for that request's acknowledgement. A retry with a different hint can receive
a complete catalog without executing the command again. Runtime-only responses
have no catalog stamp and are never promoted to a desktop catalog.

The host starts building its menu before accepting viewers. If a viewer arrives
before that asynchronous work completes, `menu_loading` distinguishes a pending
catalog from an authoritative empty menu. The shared menu shows a loading state
and preserves search as entries arrive. Later background refreshes keep existing
entries available and still revalidate commands at invocation time.

`NativeVisualInputAcceptanceTest` can profile this with
`LUMINA_ACCEPTANCE_SNAPSHOT_PROFILE=1` alongside its normal visual-input opt-in.
It reports response bytes, native request roundtrip and client parse time while
the moving fixture is streaming. These measurements describe metadata delivery,
not video, mouse-to-display or physical Compose latency.

On Omarchy with CPU H.264 at 1080p60 and the moving fixture, the catalog of 306
menu entries required 644,900 bytes in a complete response, then 11,303 bytes
per acknowledged refresh while retaining all entries on the client. A 149.98-second
run across two connections delivered 8,715 decoded frames and 90 visual input
acknowledgements. Median desktop refresh was 29 ms (p95 92 ms), compared with
646 ms (p95 689 ms) in the preceding full-response run. Initial or changed
catalogs still require a full response; this measures metadata responsiveness.

The October 3 command follow-up used the same native CPU 1080p60 path with a
moving disposable GTK fixture. Twelve navigation commands previously returned
in 641–766 ms (median 660 ms), although their keys appeared in decoded pixels in
39–93 ms. Catalog reuse reduced twelve command replies to 67–144 ms (median
118 ms), while the new run also issued concurrent desktop refreshes. Projected
command replies were 17,280–17,283 bytes and retained all 307 menu entries after
client restoration. A complete catalog still required approximately 652 KB and
676–711 ms; cold loads and changed catalogs are not covered by the reuse speedup.

The real installed-app menu path initially took 3,018–3,049 ms because permission
classification and dispatch rebuilt unrelated providers and evaluated all menu
guards. Launch validation now reads fresh application entries and checks only
the selected row's bounded ancestor path. Hidden ancestors, missing parents,
cycles and excessive depth are rejected. The disposable installed app then
launched in 93 ms and produced its host-side acknowledgement.

That final run decoded 2,266 frames across two connections and acknowledged 18
low-level inputs plus 14 semantic navigation keys. Four actual retries, including
complete and projected replies, did not execute input again. Median click/key/
scroll submission-to-decoded-pixel times were 78/51/59 ms, including pixel reads;
one scroll reached 232 ms under the deliberately heavy full-response retry workload.
These small samples do not establish input-to-photon latency or competitor
superiority. `LUMINA_ACCEPTANCE_COMMAND_PROFILE=1` enables command, concurrent
refresh and replay checks; `LUMINA_ACCEPTANCE_MENU_LABEL` opts into launching a
named disposable installed app and enforces a one-second reply limit. Physical
Compose input remains unverified while the Mac is locked. Tail-latency follow-up
is tracked in `remote-jxip.60`.

The subsequent full-catalog stress test retained CPU H.264 at 1080p60. Valid
read-only desktop refreshes now run in a bounded background lane (one active,
four total), leaving input owned by the control dispatcher. Newer command replies
take precedence over late refreshes in the client's connection-scoped cache.
Notification content is checked against current consent again before delivery.

Peers negotiate `companion_deflate_v1` for large companion replies only. The
compressed record remains authenticated and encrypted; its declared expanded
length is bounded, and malformed, truncated or trailing compressed data is
rejected. Input, clipboard, credentials, audio and files are not compressed by
this feature. A roughly 645 KB decoded JSON reply required about 345–346 KB in
the encrypted record, reducing full-response round trips from approximately
650–710 ms to 380–420 ms in this fixture. These are reply bytes, not total network
consumption; the acceptance log labels the expanded size `decoded_json_bytes`.

Decoded frame notices now replace stale notices when a consumer falls behind,
retain the latest frame for late subscribers, and clear on session changes.
Encoded H.264 reference frames are unaffected. Native video metrics are
registered before receiving workers start; the moving fixture now verifies
positive decoded FPS before disconnecting rather than accepting zero metrics.

The final 30-interaction stress sample spanned two connections. Unstressed
click/key/scroll medians were 56/59/54 ms. During full-catalog refreshes they were
84/108/107 ms, with maxima of 103/113/148 ms. Every interaction produced its
matching decoded-pixel acknowledgement, but the 125 ms tail budget still failed
on scroll. The latency issue remains open: this is neither physical Compose
presentation nor a competitor benchmark. Video prioritization and disabling
UDP segmentation did not consistently improve the tail and were not retained.
`LUMINA_ACCEPTANCE_FULL_SNAPSHOT_STRESS=1` enables this workload;
`LUMINA_ACCEPTANCE_MAX_INPUT_P95_MS=125` makes its unresolved tail a failing gate.

Cached icons now use lossless PNG high compression instead of the encoder's
fast default. They retain the same 64-pixel bound, transparency, pixel values,
content-address validation and bounded source-revision cache. On Omarchy,
196 icons with matching decoded pixels used 253,785 PNG bytes instead of
297,649 bytes (14.7% less). This measures matched icon payloads, not total
network traffic: the returned catalogs had different icon counts, so their
whole-response byte counts are not a controlled comparison.

The actual CPU 1080p60 viewer still fails the 125 ms input gate. A subsequent
90-interaction run acknowledged every input over two connections, but loaded
click/key/scroll peaks were 212/257/160 ms and one unloaded click took 378 ms.
The PNG change is a verified payload improvement, not a tail-latency fix or
physical input-to-photon measurement. The regression test checks decoded pixel
equality, dimensions, content hash, compression size and cached reuse; all 266
Linux host tests passed. Bulk traffic isolation remains tracked in
`remote-jxip.60`.

Menu icon delivery was isolated in a same-binary A/B/A experiment, using the
same CPU 1080p60 fixture and credentials. Full icon replies were approximately
645 KB of decoded JSON; temporarily removing only icon data reduced them to
69 KB. Loaded click/key/scroll medians changed from 102/100/106 ms to
84/68/60 ms. Restoring the icon data reproduced 145/216/138 ms peaks. The
first reverse sample expired its bounded fixture and was discarded.

A longer 90-interaction sample without inline icon data still failed the
125 ms gate: a loaded click took 519 ms, while unloaded click/scroll peaks
were 534/1241 ms. This establishes large icon replies as one contributor to
typical delay, without explaining every transport or frame stall. The
experimental omission hook was removed and the installed baseline restored.

The shared viewer now requests the icons of visible rows and deck buttons by
content address. Catalog replies retain labels, actions, dimensions, hashes and
glyph tint while leaving PNG bytes for bounded read-only requests (at most eight
hashes and 64 KiB of base64 per reply). Only current host catalog icons can be
resolved; supplied paths cannot cause filesystem reads or screen capture.
Requests need view permission, without acquiring input control. Returned pixels
use a connection-owned bounded cache; late replies cannot enter a replacement
session. Loading icons does not disable actions, change their hit areas or show
command feedback. This feature changes both native validation and shared UI;
clients must use a matched native build.

`LUMINA_ACCEPTANCE_VISIBLE_ICON_STRESS=1`, together with full-snapshot stress,
exercises actual bounded icon requests and verifies all requested pixels are
returned during real decoded-video input acknowledgements. It rotates catalog
hashes to cover cold loads as well as cache hits; the report's icon byte count
is base64 payload, not total network usage.

Control record writes now have a three-second deadline. If a reader stops
draining the stream, the writer fails the current request and all queued
requests instead of leaving input or lease replies waiting indefinitely.
Direct writes reset their QUIC stream on timeout, so another record cannot
follow a partially written encrypted envelope. A pinned, authenticated
loopback QUIC regression verifies backpressure, bounded failure and rejection
of the incomplete record. This is a failure-handling improvement, not bulk
traffic isolation or a latency-budget pass.

A subsequent real-device diagnostic acknowledged all 30 interactions over
two connections, but full-catalog traffic still produced click/key/scroll
peaks of 159/460/171 ms. Concurrent LAN pings reached 47–102 ms near the
460 ms key delay. That supports network congestion as a contributor; it does
not establish the cause of the entire delay. These observations used the
previous installed host and viewer, before the write-deadline change.

The final-source correctness run combined the command profile and full-snapshot
stress without the latency override: 26 low-level and semantic inputs were
acknowledged over two connections, four duplicate retries did not repeat input,
and all 306 menu entries remained intact. It decoded 1,543 frames in a
28.343-second test and published approximately 58–60 FPS with a zero-depth
decoded queue. This smaller run verifies correctness, not the unresolved tail
budget or physical Compose interaction.

The next matched test rejected explicit 16 KiB/1 ms bulk-reply pacing: loaded
click/key/scroll medians were 102/118/107 ms versus 89/115/105 ms in its fresh
baseline, and a 147 ms click still failed the tail budget. OS UDP buffer-drop
counters did not increase in that trial; those system-wide counters do not
prove the absence of network packet loss. The pacing prototype was removed.

Control renewal also exposed a distinct client stall. Input waited on a renewal
mutex even while the previous host-confirmed lease remained valid. During a
pending renewal, input now retains the previous confirmation only within its
conservative 20-second admission window (30-second TTL with a 10-second margin).
First acquisition, expiry, denial and disconnect still require confirmation or
reject input. The host independently checks authorization on every mutation.
Normal renewal scheduling is unchanged.

`LUMINA_ACCEPTANCE_PENDING_RENEWAL=1` holds the second native renewal confirmation
locally while testing the actual Linux input/decoded-pixel path. The original
client timed out at 750 ms waiting for ownership; the fixed client acknowledged
the click in 149 ms while confirmation was still held. The 23.288-second run
also acknowledged six ordinary inputs across two connections and decoded 1,241
frames. This demonstrates removal of renewal blocking, not physical display
latency or a pass of the separate 125 ms bulk-load budget.

The subsequent 30-interaction full-catalog stress run still failed that budget:
loaded click/key/scroll medians were 96/107/106 ms, with maxima of 109/134/115 ms.
All inputs were acknowledged over two connections. This supports retaining the
renewal fix while leaving the transport-tail investigation open.

### Bounding unread video

An empty application queue did not bound video already buffered inside QUIC.
An authenticated loopback regression let the host finish a third packet write
while the viewer was deliberately not reading. Both endpoints now negotiate
`video_receipts_v1`: the sender limits outstanding video packets to one RTT's
worth of frames plus one, clamped to 2–12 packets. This limits video independently
of the connection's existing file and control windows. A receipt means the
viewer has read and validated the packet envelope; it does **not** certify
decryption, video decoding or physical presentation.

The host waits before selecting another encoded frame. It preserves H.264
reference order and requests a keyframe if its bounded upstream queue overruns.
The embedded FFI host also stops forwarding dependent interframes after queue
overflow until a keyframe actually enters its queue; a dropped keyframe cannot
restore the reference chain. Recovery there waits for the platform encoder's
next keyframe. No UniFFI API or ABI changed.

Partial receipt progress and its five-second deadline survive select
cancellation. Invalid/future receipts fail the stream, duplicate receipts do
not create credit, and an explicit video pause starts a fresh wait budget on
resume. Real QUIC tests cover those paths, concurrent control traffic, and
negotiation with either endpoint lacking receipt support.

Two CPU 1080p60 full-catalog stress runs acknowledged all 30 inputs each. They
resumed a fresh picture in 138/149 ms after a seven-second media pause. Loaded
click/key/scroll medians were 66/74/62 ms and 91/91/97 ms; maxima were 82/157/119
ms and 99/103/129 ms. The repeat delivered approximately
60 decoded FPS during its loaded session. Median performance varied, and both
new runs still failed the separate 125 ms tail gate. This validates the backlog
bound and live compatibility, not a consistent latency win, physical Compose
presentation or competitive superiority. `LUMINA_ACCEPTANCE_VIDEO_PAUSE=1`
enables the prolonged pause/resume check in the visual acceptance test.

The subsequent correctness run verified the actual Kotlin/UniFFI command path:
26 semantic/low-level input acknowledgements over two connections, four duplicate
retry attempts without executing input again, all 306 menu entries retained,
and 1,659 decoded frames in 37.459 seconds. Its seven-second pause resumed in
138 ms. This run omitted the latency budget to isolate correctness; it does
not supersede the two failed stress gates above.

An October 3 deployment audit invalidated the purported previous-build
comparison: the service executes an immutable installed release. Replacing the
staging binary and restarting the unit did not switch that release. The
91/77/81 ms sample therefore is another run of the first installed candidate,
not a baseline comparison. The later exact-source host assertion also lacked
running-artifact proof. Those claims are withdrawn; the measured input and
pause acknowledgements remain observations of that installed candidate.

Install each candidate through `scripts/setup-native-cpu.py`, retaining the
same installation root and policy flags. Before **each** acceptance/comparison
run, execute on the Linux host:

```sh
python3 scripts/setup-native-cpu.py --verify-running --source-dir /path/to/candidate
```

This read-only check hashes `/proc/<MainPID>/exe` and rejects a running binary
that differs from the candidate. Installation now applies the same check
before publishing metadata, and rolls back on mismatch. A listening state,
version string, staging-file comparison or service restart is insufficient
runtime evidence.

### Long-duration CPU acceptance

`NativeSoakAcceptanceTest` runs the actual Mac Kotlin/UniFFI viewer against a
moving 1080p60 fixture without sending input or acquiring a control lease.
Every sample requires at least 48 observed frame notices/s, no one-second frame gap and a
responsive metadata read. After a five-minute warmup it limits viewer RSS
growth to 128 MiB and native/JVM thread growth to eight threads. The independent
Linux observer records host CPU/RSS/threads, requires the same process and
executable throughout, limits warmed host RSS/thread growth, and checks the
kernel journal for AMD faults/resets. These thresholds are engineering gates,
not physical-display latency or competitive quality scores.

Export a standalone JUnit classpath so an eight-hour test does not keep a
Gradle task running or prevent normal Hot Reload builds:

```sh
./gradlew :shared:engine:writeNativeAcceptanceClasspath
LUMINA_ACCEPTANCE_HOST=host:4434 \
LUMINA_ACCEPTANCE_IDENTITY_DIR=/private/verified-identity \
LUMINA_ACCEPTANCE_SOAK_SECONDS=28800 \
LUMINA_ACCEPTANCE_SOAK_LOG=build/quality/native-viewer-soak.jsonl \
java -cp "$(cat shared/engine/build/native-acceptance-classpath.txt)" \
  org.junit.runner.JUnitCore com.lumina.engine.protocol.NativeSoakAcceptanceTest
```

Run `scripts/fixtures/native-host-soak.py` on Linux for the same duration with
`--installer`, `--source-dir` and `--output`. The moving GTK fixture accepts
`LUMINA_VISUAL_DURATION_SECONDS` (30 seconds–one day) and
`LUMINA_VISUAL_WATCH_ONLY=1` to leave physical keyboard handling to the desktop.
Use a bounded transient service and leave a little extra fixture lifetime for
startup. Preserve both JSONL streams and the JUnit result; a started job or a
short smoke pass does not establish the eight-hour gate.

The initial 30-second viewer smoke decoded 1,753 frames with 56.6/60.0 FPS
samples, a 324 ms maximum frame gap, 190–219 MB RSS and 77–78 native/JVM threads.
The Linux observer's separate idle smoke validated process/hash/resource/kernel
sampling; it was not a loaded host soak.

The first isolated `31b7576` eight-hour viewer attempt failed after 2,933 seconds:
the final interval observed 44.77 FPS and a maximum 1,419 ms arrival gap. The
verified CPU host stayed running and no AMD reset appeared. That is a failed
acceptance run, not an eight-hour pass or proof of a GPU fault.

The original test collected frames on the same event loop as blocking external
process sampling. A controlled check on one real `3f7e7df` stream paused that
event loop for 500 ms three times: the original collector reported 507–519 ms
gaps while an independent collector reported 24–31 ms. The observer now runs
on `Dispatchers.Default`, resource checks use `Dispatchers.IO`, and both observers
are joined before teardown. JSON samples distinguish observed frame notices
from native delivery/decode rates and pair the largest arrival gap with its
source timestamp delta and occurrence time. This corrects measurement
interference without changing the acceptance thresholds.

A separate two-minute independent observer still recorded eight arrival gaps
over 100 ms, a 442 ms maximum, and a 34 ms p99. These residual gaps remain under
investigation. Source timestamp deltas can also reflect skipped frames or
decoder recovery; they do not identify capture as the cause by themselves.
The full-duration result remains unverified.

The corrected two-minute smoke against the unchanged verified CPU host observed
7,195 frame notices, 59.4–60.0 FPS per interval, a 55 ms maximum arrival gap,
77 live threads and eight JVM thread starts. Metadata remained responsive and
the viewer acquired no control lease. This is a short smoke pass, not evidence
that the residual delivery gaps or eight-hour reliability requirement are solved.

### JVM callback overhead

A 60-second profile of the Mac viewer recorded 3,756 Java thread starts,
approximately one per native video callback. JNA now keeps streaming callback
workers attached as daemon threads until native thread exit, using its supported
[callback thread initializer](https://raw.githubusercontent.com/java-native-access/jna/5.18.1/src/com/sun/jna/CallbackThreadInitializer.java) API. The policy applies to generated frame, encoded
packet, audio, cursor and metrics trampolines without modifying generated code.

The opt-in `LUMINA_ACCEPTANCE_CALLBACK_THREAD_RATE_LIMIT=5` gate measures total
JVM threads started, rather than only live thread count. The real viewer failed
before the change with 810 starts in 15 seconds; after the change it passed a
30-second run with two starts, 1,802 decoded frames and about 60 FPS. Three more
connections in the same JVM passed 30 seconds each, with two/one/one new thread
starts, 77–79 live threads and 55–60 FPS samples; the JVM exited normally afterward.
This removes
measured callback attachment overhead; it does not establish physical latency,
explain every frame gap or prove competitive superiority. The isolated original
eight-hour runtime was preserved until its failed terminal result; subsequent
runs must use the corrected independent observer and retain their own evidence.

## Implementation boundaries

- Capture: `lumina-capture/src/backend/wlr_shm.rs` owns bounded Wayland waits,
  buffer generations, storage lifetime, and compositor output identity.
- Scheduling: `lumina-capture/src/backend/latest.rs` owns the capture thread,
  one pending frame, pause generations, timing, cancellation and joining.
- Encoding: `lumina-encode/src/software_h264.rs` adapts OpenH264 behind the
  existing `VideoEncoderBackend` interface.
- Transport: existing authenticated QUIC sessions and encrypted media packets.
- Input: existing control leases plus corrected Linux evdev key mapping.
  The shared app now acquires control lazily before raw input, input-scoped
  companion actions, or protected configuration changes (including scroll
  direction and display selection). Its connection owns
  renewal independently of input traffic, including held keys. An applied
  acknowledgment is required; competing viewers retain read access. Concurrent
  requests share acquisition and failed acquisition has bounded retry backoff.
  The connection closes this owner before retiring its native handle, and the
  host releases ownership when that authenticated connection ends. The app's
  agreed profile is sent only after acquiring control; startup no longer sends
  an unleased configuration that the host silently rejects.
- Audio: explicit Linux speaker monitor, bounded cancellable reads, stereo
  Opus, and session-owned relays that end on disconnect. Microphone fallback
  is disabled.
- Media control: the `video_intent` action shares the existing VIEW permission
  and changes only this session's media state. Its verified `applied` response
  does not wait for desktop/menu snapshots. The shared client requires this
  acknowledgment before updating the toggle. Legacy `video` actions retain
  their snapshot response; hosts advertise support through `video_intent`.
- Desktop client: hardware decoding, a latest-frame slot owned by the exact
  native session generation, and a direct copy into a reusable Skia bitmap.
  Only dimensions and timestamps cross the UniFFI frame callback. A shared
  Compose Canvas and Box render video and controls; tools use a common Dialog.
  Android/iOS keep their session-owned native presentation surfaces.


App launching is opt-in with `--allow-app-launch` when installing the CPU host.
An existing device must separately hold the `app_launch` grant; this flag never
rewrites retained device grants.

The host process cannot open DRM devices under the launcher. The compositor
still renders the desktop through its normal display stack; this restriction
does not make a general promise that the operating system or GPU driver can
never fail.

## Desktop presentation acceptance, 2026-10-02

The Compose desktop app displayed the live Omarchy motion fixture through the
native pixel-copy path over Tailscale. A pointer click incremented the fixture
counter. Tools → Apps → ChatGPT opened the actual installed Linux application
after explicitly enabling host app launching and granting it to the existing
connection; no administration, theme or system grants were enabled. Both tool tabs appeared above moving video and accepted pointer
navigation; desktop controls occupy a small lower-right overlay rather than
reserving a footer or focused-window carousel. Headless shared UI tests cover
menu dispatch, local search, resize bounds and keyboard isolation. Live desktop
keyboard input typed `Lumina works` into the Linux fixture, and local menu
search accepted text and Escape dismissal. These checks do not prove audible
playback or establish glass-to-glass latency.

Matched LAN acceptance of the previous direct presentation path measured
median per-report capture-to-enqueue p50/p95/p99 of 17.60/191.23/211.25 ms with
BBR and 16.78/93.38/106.72 ms with CUBIC, for 1080p60 at 12 Mbps. CUBIC is now
the default; explicit BBR remains configurable. These are local results, not a
universal network ranking. Those historical reports did not establish alignment
of host and viewer clocks, so they cannot support one-way latency or a causal
comparison of congestion controllers. Their exact measurement provenance has
not been established here; the numeric record is retained without reconstructing
it.

Pipeline diagnostics now use schema 2: unavailable stages are `null`, and live
capture-to-present is unmeasured because host and viewer clocks are not
synchronized. Measured decode and local native enqueue/cache work remain
available; enqueue is not compositor presentation, Skia drawing or display
scan-out. An in-process probe may report the sum of its local stage durations.
The separate same-host GTK event/draw and copied-frame timestamp evidence does
not subtract viewer wall time from host time. No glass-to-glass latency claim
is established.

### CPU H264 analysis benchmark

CPU H264 uses exact whole-frame change detection with a retained immutable
capture frame. It skips unchanged desktops and avoids copying a second pixel
baseline or building tile rectangles that this encoder does not consume.
Other encoders retain their existing tile analysis.

From `rust/`, run `cargo run -p lumina-capture --example frame_analysis_bench -- 128`.
The bounded old/new/old comparison uses complete 1080p frames allocated before
timing: distinct frames with identical pixels, a single visible edge pixel,
a sparse moving marker, and a full change. It verifies detection parity and
prints JSON with analysis p50/p95 in microseconds. The default uses the existing
development profile; these results exclude capture, encoding, transport,
decoding and display latency. They do not establish live streaming performance.

### Bounded native video datagrams

The host must explicitly opt into the development-only
`--experimental-video-datagrams` flag. Automatic activation remains disabled:
a live Omarchy candidate failed the 1080p60 cadence and loaded-input gates.
With that opt-in, native codec-reporting QUIC peers negotiate
`video_datagrams_fec_v1` after the
pinned authenticated handshake. This sends the existing encrypted VideoPacket
in MTU-bounded fragments, with four Reed–Solomon repair shards per sixteen data
shards. TLS, directional video AEAD and monotonic nonce checks remain intact.
Peers without this negotiated capability retain their existing framed transport;
input and companion commands continue on authenticated reliable streams.

The receiver orders complete frames within a four-frame, 16 MiB window. Ordinary
frames expire after 35 ms; keyframes have a 120 ms budget for reference refreshes
that span QUIC's startup congestion window. An unrepaired or expired frame
invalidates queued decoder references and requests a keyframe. Later dependent
frames cannot bypass that recovery. The QUIC send queue is limited to 16 KiB and
sends have matching deadlines, so blocked media cannot enqueue megabytes of old
frames. Cumulative reader receipts run independently of media; they enforce a
five-second stalled-reader limit without granting per-frame delivery credit.
Requested media pauses reset that limit on resume.

Regression coverage includes reordered and erased fragments, duplicate and
malformed records, storage exhaustion, stale complete frames, nonce ordering,
AEAD rejection of altered repaired data, real QUIC loss injection and missing
reference recovery, plus pinned authenticated video/control round trips. A real
100 KB keyframe reproducibly failed the initial blanket 35 ms send budget; the
separate bounded keyframe budget resolves that startup test. These are transport
checks, not evidence of physical-display latency or long-running Omarchy quality.
Live input/video acceptance is still required before claiming the latency issue
is resolved. Encoded-payload metrics exclude repair packets and QUIC overhead;
they are not a measurement of total network consumption.

The first real Omarchy candidate decoded 751 observed frames in its initial
15-second sample (47.46 FPS) and had a 608.59 ms arrival gap, failing the cadence
and 125 ms gap gates. Ten GTK-confirmed inputs across two connections completed,
but deliberately concurrent full catalogs produced 136/149/148 ms maximum
click/key/scroll timings, failing the 120 ms input budget. These short samples
do not establish a speedup. The prior CPU host was restored after testing; the
experimental path needs further congestion and recovery diagnosis before it can
become the default. Sharing metadata publishes the new process PID on restart;
its changing file hash is expected and is separate from retained trust material.
