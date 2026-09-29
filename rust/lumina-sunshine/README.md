# lumina-sunshine

Native, bounded Sunshine GameStream protocol sessions for Lumina. The
crate returns encoded access units and deliberately has no platform decoder,
rendering, JNI, or UI dependencies.

`pair` performs the PIN ladder, validates the host's signed PIN commitment,
and stores its pinned certificate. `Session::start` requires that certificate, checks the host's
advertised codec, launches the selected desktop session without cancelling an
existing one first, and owns cancellation only for the session it launched.
`poll_frame` limits each receive pass to 32 datagrams of at most 2048 bytes and
reports a ten-second stall.

The protocol implementation is the pinned Apache-2.0 Starfire clean-room core;
see `NOTICE-STARFIRE`.

## Current limits and validation

Android has an independent MediaCodec surface and explicit start/stop in the
streaming viewport. The Android adapter selects the intersection of host
advertising and local decoder support for AV1, HEVC, or H.264. iOS has a separate
Swift `AVSampleBufferDisplayLayer` surface for H.264 and HEVC. The desktop
adapter uses the owned Sunshine session, bounded software RGBA decode, Compose
Skia presentation, and bounded PCM playback; live host interoperability and
cross-platform release support remain unverified.

The recorded Android emulator and iOS simulator observations are partial
evidence, not a general release claim. See
[`docs/CAPABILITY_EVIDENCE.json`](../../docs/CAPABILITY_EVIDENCE.json) for the
dated scenarios and limits.

Sunshine control v2 and the advertised RI-key media modes are implemented with
bounded receive parsing: control/video use AES-GCM, while Sunshine audio's
compatibility mode uses its specified AES-CBC/PKCS#7 format. Control-v2 input
uses the standard four-byte control header followed by the NV input packet
inside one authenticated envelope. Legacy chained input encryption is used
only when control-v2 is not negotiated. Unknown or unsupported host encryption
flags fail before
ANNOUNCE; audio CBC is intentionally documented as non-AEAD and is never
treated as an authentication proof. The native session validates and bounds
encoded audio packets in a per-session queue for continuity. The Android path
decodes those packets and uses a bounded RTP-timestamp-paced PCM queue with an
explicit startup latency and 32-bit RTP timestamp wrap handling before platform
playback. The audio FEC packet class is retained as an observable event, but
parity recovery is not enabled: the local audio wire structures do not contain
a capture-locked group geometry. The audio clock is therefore aligned to local
monotonic time, not claimed as a shared Sunshine video clock.
Physical-device, sustained/reconnect, public/off-site, and packaged iOS
acceptance remain unknown unless the manifest records new evidence.

Sunshine endpoints accept DNS names, IPv4 literals, and bracketed IPv6
literals (`[address]` or `[address]:port`). An optional port is Sunshine's
configured base port (HTTP/pairing); HTTPS is base-5 and RTSP is base+21.
The conventional server video/control/audio family is base+9/+10/+11, but
SETUP remains authoritative for the ports returned by a particular host.
Each session allocates independent ephemeral video/audio receive sockets before
RTSP SETUP and advertises those actual ports. The RTSP response remains the
authority for the host's media ports.

Tests cover codec bits, codec-specific SDP, server PIN proof rejection,
multiblock assembly, stale packets, keyframe recovery, captured video
Reed-Solomon recovery and loss beyond the parity budget, RTP audio parsing,
bounded audio clock pacing and timestamp wrap, legacy input encryption, and
reconstruction of a captured HEVC frame with packet loss. They do not replace a
real device session, sustained playback, cross-stream A/V clock validation,
audio parity recovery, live mandatory-media interoperability, or reconnect
acceptance test.

The opt-in `probe` example uses `SUNSHINE_HOST`, `SUNSHINE_PIN`, and
`SUNSHINE_CODEC` (`av1`, `hevc`, or `h264`). Start it while entering the same
PIN in Sunshine. It keeps its identity in memory and reports 30 seconds of
received frame counts without printing protocol errors or session secrets.
