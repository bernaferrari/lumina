# lumina-sunshine

Native, bounded Sunshine GameStream protocol sessions for LuminaFlex. The
crate returns encoded access units and deliberately has no platform decoder,
rendering, JNI, or UI dependencies.

`Identity::pair` performs the PIN ladder and stores the returned server
certificate. `Session::start` requires that certificate, checks the host's
advertised codec, launches the selected desktop session without cancelling an
existing one first, and owns cancellation only for the session it launched.
`poll_frame` limits each receive pass to 32 datagrams of at most 2048 bytes and
reports a ten-second stall.

The protocol implementation is the pinned Apache-2.0 Starfire clean-room core;
see `NOTICE-STARFIRE`.
