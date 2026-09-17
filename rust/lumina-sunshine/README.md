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
companion viewport. Shared UI currently enforces AV1; HEVC is implemented at
the protocol/decoder boundary but is not enabled as an automatic fallback.
The available Vega host advertises HEVC/H.264 only. Live acceptance is pending
the user's codec choice and entering Lumina's PIN in Sunshine's web interface.
Do not describe the current implementation as a verified live stream.

The transport currently negotiates plaintext media/control. Hosts requiring
encrypted media are rejected without changing their policy. For remote use,
encrypted media support remains required unless using a trusted encrypted
network such as Tailscale with compatible Sunshine policy. Audio is drained
for session continuity but not played. Desktop/iOS surfaces are unsupported.
Custom Sunshine ports and IPv6 are not yet supported by the FFI.

Tests cover codec bits, codec-specific SDP, server PIN proof rejection,
multiblock assembly, stale packets, keyframe recovery, and reconstruction of
a captured HEVC frame with packet loss. They do not replace a real Android
session, sustained playback, or reconnect acceptance test.

The opt-in `probe` example uses `SUNSHINE_HOST`, `SUNSHINE_PIN`, and
`SUNSHINE_CODEC` (`av1`, or explicitly `hevc`). Start it while entering the same
PIN in Sunshine. It keeps its identity in memory and reports 30 seconds of
received frame counts without printing protocol errors or session secrets.
