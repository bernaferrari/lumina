# Evidence-backed quality bar

Lumina does not call itself “9/10 everywhere” because it compiled or looked
good in one screenshot. The claim gate is `make quality-9` and covers the full
test/security gate, release-mode latency, repeated authenticated reconnects
under deterministic datagram loss/reordering with RSS/thread growth budgets,
runtime codec activation, privacy-safe diagnostics, real-device UX,
accessibility, and a controlled competitor bakeoff.

Run the engineering gate:

```bash
make quality-9
```

Run the final claim gate after placing physical evidence in
`build/quality/device/`:

```bash
REQUIRE_DEVICE_EVIDENCE=1 make quality-9
```

The final gate requires these files. Each uses schema 2. A score alone is rejected. Required fields are:

- `schema: 2`, `passed: true`, `score` between 0 and 10, and `summary`.
- `source_revision` equal to the current full Git revision and `captured_at` in
  UTC, no more than 30 days old and not in the future.
- `artifacts`, at least two `{role, path, sha256}` records for the tested host and
  viewer binaries, with `role` set to `host` and `viewer`. Paths are relative to this checkout; the gate hashes the
  existing files and rejects changed or missing binaries.
- `raw_results`, a `{path, sha256}` record for the measurements or observation
  log. Keep the original results in the checkout's ignored build directory.
- `scenarios`, `{id, passed: true}` records for every required scenario listed
  in `scripts/quality-evidence.mjs` for that area.
- For competitor evidence, `products` records with `name` and `version` for
  Lumina, RustDesk and Chrome Remote Desktop.

The required files are:

- `mobile.json`: Android and iOS connect, permission, session, keyboard,
  rotation, background/foreground, reconnect, and thermal tests.
- `desktop.json`: macOS, Windows, and Linux host/viewer session tests including
  multi-monitor, clipboard, file transfer, and sleep/wake.
- `accessibility.json`: touch target, Dynamic Type/font scaling, keyboard-only,
  focus order, screen-reader labels, contrast, and reduced-motion results.
- `competitor.json`: the same devices, network profile, resolution, codec,
  workload, and measurement method for Lumina, RustDesk, and Chrome Remote Desktop.

The scorecard refuses to infer device quality from compile-only CI. Until all
required evidence exists and every score is at least 8.5, its top-level
`nine_everywhere` field remains `false`.

One caveat the gate cannot remove: passing `make quality-9` — even with
`REQUIRE_DEVICE_EVIDENCE=1` — proves engineering hygiene, not device quality.
A green run certifies that the specified checks executed and the recorded
evidence met its thresholds on the machines and devices where it was captured.
It does not certify that other hardware, networks, or configurations behave
the same, that the thresholds themselves are sufficient for any particular
user, or that the product is free of defects the procedure does not probe.
Treat a pass as a ledger of what was measured, not as a guarantee about the
device experience.

Platform-specific capability claims are recorded separately in the versioned
[capability/evidence manifest](CAPABILITY_EVIDENCE.md). Its `unknown` result is
intentional: physical-device, public/off-site, and CI-to-runtime gaps are not
treated as passing evidence.

## Repeatable native device checks

Use the signed candidate and a fresh test identity. Record the exact host and viewer
artifacts, OS versions, device models, network route and timestamps in the raw log.
Keep credentials, invitations and personal screen content out of the log. Run each
step separately on Android and iOS as viewers, then Linux, macOS and Windows.
iOS hosting is unavailable. A simulator run cannot qualify a physical device.

1. Pair by QR or address. Compare the displayed identity and confirm the saved host.
   Deny the relevant permission once, restore it, and confirm the session can start.
2. Stream a moving clock. Verify the first picture advances, send a unique string
   to a scratch editor, and check the host sees it exactly once.
3. On phones, rotate both ways and tap a known target after each rotation.
   Background, lock, unlock and resume. Verify fresh frames and no stuck keys.
   Record thermal behavior during the sustained session.
4. On desktops, switch monitors, round-trip clipboard text and a test file,
   verify the file hash, sleep and wake, and complete the eight-hour soak.
5. Interrupt the route, restore it, and record the reconnect time. Disconnect,
   verify the host releases the viewer and stops accepting input, then reconnect
   once more to detect stale ownership.

Use one result per platform and step. For example, `ios/rotation` cannot stand
in for `android/rotation`. Print the complete list from the repository root.

```sh
node --input-type=module -e 'import {requiredScenarios as s} from "./scripts/quality-evidence.mjs"; console.log([...s.mobile_device, ...s.desktop_device].join("\n"))'
```

## Controlled competitor procedure

The [current competitor research](research/remote-desktop-competitors.md) records
published capabilities and platform limits. Vendor documentation establishes
what a product advertises, not its measured speed, reliability or security.
Lumina's current overall assessment is approximately 6.5/10 as a broadly usable
release product, or 7.5/10 on the tested Omarchy/Mac setup. RustDesk's provisional
product assessment is approximately 8/10 based on its shipping coverage and
documented deployment options. These are subjective product-readiness judgments,
not benchmark scores, external audits or entries in the machine-readable gate.

The October 3 native CPU 1080p60 acceptance delivered 90 visual input
acknowledgements over two connections and 8,715 decoded frames in 149.98 seconds.
Median desktop metadata refresh was 29 ms; input submission to matching decoded
pixels was approximately 52–53 ms. Neither measures physical Compose presentation
or establishes a win over another product. Details and limitations are in
[the native CPU guide](native-cpu-engine.md).

A subsequent full-catalog stress sample acknowledged all 30 inputs across two
connections. Background refreshes and negotiated reply compression reduced
loaded click/key/scroll medians to 84/108/107 ms and full replies to approximately
380–420 ms. One scroll response still reached 148 ms and failed the 125 ms tail
budget. Fresh decoded-frame delivery and native metric registration now have
regression coverage. This improves the tested path without changing the
provisional ratings or establishing physical display or competitive superiority.

Control renewal now allows input to use its still-valid previous confirmation
while a background reply is pending, with a ten-second TTL margin. An exact
real-host regression changed from a 750 ms timeout to a decoded click at 149 ms
while confirmation remained held; denial and disconnect stay fail-closed.
The following bulk-load sample still reached 134 ms for a key response, so the
125 ms tail gate remains open and the provisional rating is unchanged.

Negotiated viewer receipts now bound unread video independently of QUIC's bulk
window. Authenticated real-QUIC coverage verifies the bound while control stays
responsive, old-peer compatibility, partial receipt cancellation, invalid
receipts and timeout. Two Omarchy CPU 1080p60 runs each acknowledged 30 inputs
and resumed video after a seven-second pause; the repeat held about 60 decoded
FPS under catalog refresh. Both still failed the 125 ms input-tail gate
(157/129 ms maxima), and median improvements were not consistent. Embedded
host queue overflow now waits for a queued keyframe before forwarding dependent
frames. These are correctness improvements, not evidence of a higher product
rating or a competitor win.

An October 3 running-executable audit found that staging-file replacement plus
service restart did not switch the immutable installed CPU release. The claimed
previous-build comparison is invalid, and the latest-host assertion was not
proved by those checks. Ratings are unchanged. Subsequent evidence must verify
the actual `/proc/<MainPID>/exe` hash against each selected candidate before
testing; the installer now verifies it before accepting an update.

### Competitive acceptance boundaries

| Category | Evidence required before claiming a win |
| --- | --- |
| Setup and daily use | Fresh installation by a new user, permission guidance, verified pairing, reconnect after reboot, and successful updates with recovery; time and failed attempts recorded |
| Input and cursor | Accurate stationary and moving clicks, double/right/middle click, held drag, trackpad and wheel, physical key chords, IME, focus-loss release, overlay isolation, correct cursor shape and a discoverable exit |
| Video and responsiveness | Actual input-to-photon and glass-to-glass percentiles, frame pacing, text readability and high-motion quality at equivalent delivered quality, including narrow/resized/high-DPI windows |
| Recovery | Repeated real sessions through network interruption, lock/unlock, sleep/wake and display changes; no stuck input or silently frozen picture; outage recovery timed after the route becomes available |
| Stability and efficiency | At least an eight-hour active workload, warm resource baselines and bounds, no host/GPU resets, measured CPU/GPU/RSS/bytes and client thermal behavior at comparable quality |
| Useful features | Real audio playback, clipboard and file round trips, cancellation/resume, multiple displays, and the advertised host/viewer combinations |
| Privacy and security | Endpoint identity verification, scoped/revocable grants, credential handling, independent relay threat testing, and security review; algorithm names alone are insufficient |
| Distribution and platforms | Signed install/update/rollback evidence for each advertised release target, explicit login/unattended/Wayland boundaries, and actual off-site relay acceptance |

Run each product's default configuration as a separate ease-of-use test. For
matched trials, record versions, settings, acceleration, route (direct or
relayed), resolution, codec and delivered quality. A forced identical codec
can disadvantage a product's best path, so also compare equivalent visual
quality with each product's normal codec selection. Count host plus viewer
resources and all network traffic; encoded video payload alone is insufficient.
In-app latency counters can describe different pipeline stages and must not be
ranked against each other without a shared external measurement.

Use a 10-minute static-workload segment and a 10-minute high-motion segment at
the same resolution and refresh rate. Record glass-to-glass p50/p95/p99 with a
high-frame-rate camera, input-to-photon p50/p95/p99, host CPU/GPU, viewer CPU,
memory, bandwidth, dropped frames, reconnect time after a 5-second outage, and
battery/thermal change on mobile. Repeat at LAN, 40 ms/1% loss, and 100 ms/3%
loss. Randomize product order and run at least three trials. A superiority claim
requires the raw results, not subjective impressions.

The requested next acceptance focus is desktop Compose Hot Reload and the real
Omarchy host. Android end-to-end testing is outside the user's current scope;
shared compilation does not establish Android or iOS runtime superiority.
Remaining implementation work is tracked in Beads: `remote-d76.15` owns the live
comparison after the completed `.13` research; `remote-jxip.51` physical input,
`.38`/`.53` cursor fidelity, `.60` input tail latency during full-response retries,
`.36` persistent GPU modes and long soak,
`remote-tjq4.8` release distribution, and `remote-d76.14` relay-independent
endpoint authentication. An aggregate rating cannot excuse a failing critical
interaction, host crash or security boundary.

## Privacy-safe diagnostics

`scripts/support-bundle.sh` uses an explicit allowlist. It includes only build
metadata and generated quality JSON. It excludes logs, environment variables,
credentials, identities, IP addresses, hostnames, clipboard data, screenshots,
remote endpoints, and user files.
When the app has run, the bundle also includes `runtime-health.json`: aggregate
launch/clean-shutdown/crash counts, timestamps, platform, and a sanitized
exception-class category. It never includes exception messages or stack traces.

The bundle's `system.json` also records the product version, Git revision, OS,
architecture, kernel, and UTC capture time. This is a safe build-identity note
for the archive; it identifies what was captured without claiming that the
identified build passed a platform runtime gate.
