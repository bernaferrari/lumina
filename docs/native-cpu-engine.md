# Native CPU streaming engine

Lumina can capture, encode, transport, decode, and inject input independently
of Sunshine. The Linux CPU host uses compositor-provided shared memory and
source-built OpenH264. The Mac client can decode its H.264 access units through
VideoToolbox and retain pixel buffers for direct presentation.

This is an engineering milestone. Installation, pairing in the shared UI,
native audio acceptance, physical Android acceptance, and a matched comparison
with Sunshine remain tracked under Beads epic `remote-jxip`.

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

Launch through `lumina-cpu-launch`; the example assumes an existing private
credential file and uses a separate port to allow a reversible trial:

```bash
build/native-cpu/lumina-cpu-launch build/native-cpu/lumina-host-agent \
  --bind 0.0.0.0:4434 --no-nearby \
  --codec h264 --fps 30 --max-width 1280 --max-height 720 \
  --bitrate-kbps 2000 \
  --identity-dir "$HOME/.config/lumina-native/identity" \
  --trust-store "$HOME/.config/lumina-native/trust.json" \
  --device-password-file "$HOME/.config/lumina-native/credential" \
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

The initial pointer workload sent changes every 33 ms; identical captures are
intentionally skipped on a static desktop. These are capture and decoded
cadence measurements, not end-to-end display/input latency or visual
acceptance. The VP9 and H.264 decode results measure different client paths;
they do not establish superiority over Sunshine. The synchronous 1080p
pipeline currently delivers about 30 fps despite its 60 fps configuration:
capture, analysis, and encoding take about 18, 7.5, and 7.8 ms respectively.
A bounded capture/encode pipeline is still needed for sustained 60 Hz.

`capture_probe` measures bounded capture; `capture_encode_probe` reports CPU
pipeline stage times; `video_bakeoff` reports real encrypted session cadence,
startup, decoder time, and lease-owned pointer input. Its `--zero-copy` mode
requires a hardware decoder and avoids the CPU RGBA conversion. The isolated
kernel input fixture reads only the test host's virtual input device and
verifies harmless F24 press/release.

## Implementation boundaries

- Capture: `lumina-capture/src/backend/wlr_shm.rs` owns bounded Wayland waits,
  buffer generations, storage lifetime, and compositor output identity.
- Encoding: `lumina-encode/src/software_h264.rs` adapts OpenH264 behind the
  existing `VideoEncoderBackend` interface.
- Transport: existing authenticated QUIC sessions and encrypted media packets.
- Input: existing control leases plus corrected Linux evdev key mapping.
- Client: existing hardware decoder and direct presentation interfaces.

The host process cannot open DRM devices under the launcher. The compositor
still renders the desktop through its normal display stack; this restriction
does not make a general promise that the operating system or GPU driver can
never fail.
