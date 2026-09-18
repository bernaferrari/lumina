# lumina-sunshine

Native, bounded Sunshine GameStream protocol sessions for LuminaFlex. The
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
Swift `AVSampleBufferDisplayLayer` surface for H.264 and HEVC; the desktop
adapter deliberately reports Sunshine streaming as unavailable.

The recorded Android emulator and iOS simulator observations are partial
evidence, not a general release claim. See
[`docs/CAPABILITY_EVIDENCE.json`](../../docs/CAPABILITY_EVIDENCE.json) for the
dated scenarios and limits.

Sunshine media remains plaintext-only in this backend: hosts requiring mandatory
media encryption are rejected without changing their policy. Legacy Sunshine
input is still AES-GCM encrypted on one ordered control channel even when media
encryption is disabled. The native session validates and bounds encoded audio
packets in a per-session queue for continuity, but no platform playback path is
wired, so Sunshine audio is not played.
Physical-device, sustained/reconnect, public/off-site, and packaged iOS
acceptance remain unknown unless the manifest records new evidence.
Custom Sunshine ports and IPv6 are not yet supported by the FFI.

Tests cover codec bits, codec-specific SDP, server PIN proof rejection,
multiblock assembly, stale packets, keyframe recovery, legacy input encryption,
and reconstruction of a captured HEVC frame with packet loss. They do not
replace a real device session, sustained playback, audio playback, mandatory
media-encryption support, or reconnect acceptance test.

The opt-in `probe` example uses `SUNSHINE_HOST`, `SUNSHINE_PIN`, and
`SUNSHINE_CODEC` (`av1`, `hevc`, or `h264`). Start it while entering the same
PIN in Sunshine. It keeps its identity in memory and reports 30 seconds of
received frame counts without printing protocol errors or session secrets.
