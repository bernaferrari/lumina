# Sunshine GameStream AV1 feasibility research

Date: 2026-09-17

This note describes the shortest credible path to a native continuous Sunshine
client. It is based on current Sunshine source, the public Moonlight protocol
headers for wire facts only, and the clean-room Apache-2.0 Starfire project.
Moonlight-common-c is GPL-3.0 and is therefore not a dependency or source for
this product.

## Status note — 2026-09-18

This is a dated feasibility note, not the current capability contract. Since it
was written, LuminaFlex added a native bounded session path, Android MediaCodec
and iOS `AVSampleBufferDisplayLayer` adapters, and live emulator/simulator
observations. Desktop Sunshine and Sunshine audio playback now have bounded
source-level paths, while live host interoperability, mandatory media
encryption, physical-device acceptance, and public/off-site acceptance remain
partial or unknown as recorded in the [capability/evidence manifest](../CAPABILITY_EVIDENCE.json).
The historical blockers below describe the state on 2026-09-17 and should not
be read as saying that no session state machine exists today.

## Finding

This is a multi-plane protocol implementation, not an RTSP-only feature. The
minimum path is pairing and launch over the host HTTP API, the customized RTSP
session, the ENet control connection, encrypted media (when requested), RTP
reassembly/FEC, and an AV1 decoder. Starfire is the most useful permissively
licensed starting point: its `starfire-core` already has clean-room pairing,
launch, RTSP, control, and video seams. It is not an AV1 solution today: its
README lists AV1 as roadmap work, and its current implementation and fixtures
are HEVC-focused. It also targets Windows/macOS, so Android/Linux integration
and a decoder remain product work.

## Connection and negotiation sequence

1. Pair the client and obtain the host identity and credentials. The client
   then uses the authenticated `/serverinfo`, `/applist`, and `/launch`
   endpoints. Launch supplies the RTSP URL, the session media key/IV, control
   connection data, and the host-selected UDP ports.
2. Complete RTSP in this order: `OPTIONS`, `DESCRIBE`, `SETUP` for video,
   audio, and control, `ANNOUNCE`, then `PLAY`. Sunshine registers exactly
   those methods and its `SETUP` response returns per-plane server ports plus
   `X-SS-Connect-Data` for control or `X-SS-Ping-Payload` for media.
3. `DESCRIBE` exposes the custom `x-ss-general` encryption attributes. When
   AV1 is active, the SDP advertises `a=rtpmap:98 AV1/90000`. The client must
   treat that as a negotiated host capability, not assume an AV1 capability
   bit from `/serverinfo`; Starfire documents that the commonly reported bit
   is still unverified against hosts.
4. `ANNOUNCE` must contain the fixed Sunshine video/audio attributes (viewport,
   FPS, packet size, bitrate, encoder and QoS fields, FEC settings, and
   encryption mode). Missing attributes are rejected by current Sunshine.

Sources: [Sunshine `rtsp.cpp`](https://github.com/LizardByte/Sunshine/blob/master/src/rtsp.cpp),
[Starfire RTSP implementation](https://github.com/Remade-With-Rust/starfire/blob/main/crates/starfire-core/src/rtsp.rs),
and [Starfire architecture](https://github.com/Remade-With-Rust/starfire/blob/main/docs/02-architecture.md).

## Video RTP and AV1

Sunshine sends an RTP header followed by four reserved bytes and its
`NV_VIDEO_PACKET` header. The packet metadata carries frame index, stream packet
index, SOF/EOF/PICDATA flags, and Reed-Solomon FEC shard information. The SOF
packet has an eight-byte short frame header; the coded payload follows it. RTP
timestamps use a 90 kHz clock. A frame must be collected by frame and packet
index, repaired from parity, and only then passed to the codec.

The RTP layer does not need to parse AV1 OBUs: it reassembles the opaque coded
access unit. A decoder still has to consume the resulting AV1 data. `dav1d` is
a viable software fallback, subject to its own license and Android packaging;
hardware decoding is a separate platform seam. The host's AV1 SDP negotiation
and a real capture are required before claiming interoperability.

Sunshine's sender and packet layout are in [Sunshine `stream.cpp`](https://github.com/LizardByte/Sunshine/blob/master/src/stream.cpp).
The independent wire-oriented reference is [Moonlight `VideoDepacketizer.c`](https://github.com/moonlight-stream/moonlight-common-c/blob/master/src/VideoDepacketizer.c);
use it for packet facts only, not as reusable code. [Moonlight `Limelight.h`](https://github.com/moonlight-stream/moonlight-common-c/blob/master/src/Limelight.h)
defines AV1 codec format constants.

## Encryption and control dependencies

Sunshine can wrap RTSP messages in an AES-GCM envelope containing a big-endian
type/length word, sequence number, and 16-byte tag. Current source derives the
12-byte IV from the sequence and uses direction suffixes (`CR` for client
requests and `HR` for host responses). Media encryption uses a per-packet
counter IV and a direction suffix; the launch-provided RI key/IV must be kept
with the session.

For modern clients, control is reliable UDP through ENet on the port returned by
RTSP. The peer is created with `X-SS-Connect-Data`, then input, keepalive, loss
statistics, and IDR/recovery messages use the Sunshine control packet formats.
The encrypted control header is little-endian, starts with type `0x0001`, and
contains a sequence used by the AES-GCM nonce. This handshake is mandatory for
interactive streaming even if the first video packets arrive. Older TCP control
fallbacks exist in Moonlight, but should not be the primary design.

Primary wire references: [Moonlight `ControlStream.c`](https://github.com/moonlight-stream/moonlight-common-c/blob/master/src/ControlStream.c)
and [Sunshine `rtsp.cpp`](https://github.com/LizardByte/Sunshine/blob/master/src/rtsp.cpp).
The Moonlight implementation is GPL-3.0; see its [license](https://github.com/moonlight-stream/moonlight-common-c/blob/master/LICENSE.txt).

## Starfire suitability and licenses

[Starfire](https://github.com/Remade-With-Rust/starfire) is Apache-2.0 and
explicitly documents a clean-room implementation. Its `starfire-core` API
already models `RtspClient`, `RtspSession`, `AnnounceConfig`, RTP headers,
frame access units, and FEC, while its workspace uses permissive dependencies
including `rusty_enet` (MIT), `aes-gcm`, `rustls`, `quick-xml`, and pairing
crypto. The project states its protocol observations are not an authoritative
public specification, which matches the need for Sunshine packet captures.

It is therefore a better starting seam than reimplementing discovery, pairing,
RTSP, ENet, and FEC independently. Before adoption, isolate the crate behind
our own interface, audit every transitive license, add Linux/Android transport
and JNI bindings, and implement/test AV1 access-unit output. Do not advertise
AV1 support merely because the enum exists: the README roadmap still says
“AV1 + H.264 at parity with the HEVC path” is unfinished. See the [Starfire
video source](https://github.com/Remade-With-Rust/starfire/blob/main/crates/starfire-core/src/video.rs),
[license](https://github.com/Remade-With-Rust/starfire/blob/main/LICENSE), and
[clean-room policy](https://github.com/Remade-With-Rust/starfire/blob/main/docs/clean-room-policy.md).

## Concrete blockers and next work

- Capture one complete Sunshine AV1 session, including `/launch`, RTSP SDP,
  encrypted and plaintext variants, ENet connect, FEC loss, and an IDR request.
  There is no stable public GameStream specification to replace this fixture.
- Add a native GameStream session state machine to the existing probe path;
  discovery alone cannot produce a stream.
- Decide whether to adapt Starfire's protocol core or extract only its
  permissively licensed modules. Either route needs Android/Linux sockets,
  lifecycle cancellation, and JNI-safe bounded buffers.
- Add an AV1 decoder seam (dav1d or platform codec), surface frame loss and
  decoder reset, and prefer AV1 only after SDP and decoder capability checks.
- Treat pairing certificates, RI key/IV, control tokens, and media frames as
  authenticated session data. Never expose them through an external service or
  accept arbitrary client-supplied commands/paths.

The shortest viable implementation is thus: adapt Starfire's clean-room
protocol core, validate and complete its AV1/FEC path against Sunshine captures,
then add a platform decoder and JNI bridge. A from-scratch implementation is
possible, but should be planned as the same six protocol planes rather than as
one RTP feature.

## September 17: legacy input transport and Android gestures

Touch and Trackpad use the video viewport itself; the separate gesture pad is
reserved for Hyprland window/workspace commands. Shared Compose code handles
letterboxing, inverse zoom/pan coordinates, pinch, wheel scrolling, drag release,
and bounded pointer inertia. Android queues ordered input off the UI thread and
tags it with the exact native connection so reconnections discard stale input.

Legacy input is encrypted even with control/media encryption disabled. The
[Sunshine legacy handler](https://github.com/LizardByte/Sunshine/blob/v2026.516.143833/src/stream.cpp)
expects an AES-128-GCM tag prefix, a big-endian encrypted-payload length, and a
16-byte IV initialized from the launch RI key ID. Packets with at least 32 bytes
of encrypted payload update that shared IV from their last 16 bytes. Lumina keeps
all legacy input on one reliable ordered ENet channel. This does not implement
modern encrypted control/media. Sending unwrapped Starfire input is invalid.

An isolated Omarchy input lab received absolute/relative motion, click/release,
wheel and arrow events while the native HEVC probe delivered 1800 frames over
30 seconds. Android live motion and direct taps also worked in portrait and
landscape, including a stream restart after rotation. A later Android session
disconnected after about 108 seconds; sustained-session acceptance remains open.

The companion UI now exposes bounded native Sunshine Unicode input. The host
encodes one reliable input packet per Unicode code point, while semantic
`paste_text` remains preferred when the host advertises it. Live Linux editor,
keyboard-layout, and composition acceptance remains open. Navigation and
modifier shortcuts remain available. Tests cover the legacy encryption envelope
and IV chaining, bounded Unicode encoding, letterbox/zoom math, click/drag
cancellation, scroll versus tap, pinch in both modes, and inertia cancellation
on a new contact. Physical-device feel has not yet been evaluated.
