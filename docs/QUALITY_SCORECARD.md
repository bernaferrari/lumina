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

The final gate requires these files. Each uses
`{"schema":1,"passed":true,"score":8.5,"summary":"…"}` as its base schema:

- `mobile.json`: Android and iOS connect, permission, session, keyboard,
  rotation, background/foreground, reconnect, and thermal tests.
- `desktop.json`: macOS, Windows, and Linux host/viewer session tests including
  multi-monitor, clipboard, file transfer, and sleep/wake.
- `accessibility.json`: touch target, Dynamic Type/font scaling, keyboard-only,
  focus order, screen-reader labels, contrast, and reduced-motion results.
- `competitor.json`: the same devices, network profile, resolution, codec,
  workload, and measurement method for Lumina, RustDesk, and AnyDesk.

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

## Controlled competitor procedure

Use a 10-minute static-workload segment and a 10-minute high-motion segment at
the same resolution and refresh rate. Record glass-to-glass p50/p95/p99 with a
high-frame-rate camera, input-to-photon p50/p95/p99, host CPU/GPU, viewer CPU,
memory, bandwidth, dropped frames, reconnect time after a 5-second outage, and
battery/thermal change on mobile. Repeat at LAN, 40 ms/1% loss, and 100 ms/3%
loss. Randomize product order and run at least three trials. A superiority claim
requires the raw results, not subjective impressions.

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
