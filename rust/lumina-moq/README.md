# lumina-moq

MOQ-labeled Lumina sessions today run over the same QUIC video/control streams as the default path; the relay only negotiates metadata (`agreedTransport: MOQ`).

## Roadmap

| Phase | Deliverable | Status |
|-------|-------------|--------|
| **Now** | Capability tag + `MoqConnection` on direct QUIC | Shipped |
| **Next** | [moq-lite](https://datatracker.ietf.org/doc/draft-lcurley-moq-transport/) catalog tracks (video + control) on top of QUIC | Planned |
| **Relay WAN** | Direct host reachability for MOQ/QUIC; otherwise WebRTC via relay | Documented in settings |
| **Interop** | Align with IETF MOQ when moq-rs / moq-lite stacks stabilize | Research |

## Dependencies

- `lumina-transport` — QUIC connection, Lumina framing
- `lumina-relay` — `session_transports` stores negotiated wire name

## Related

- `plans/transport-preference.md` — user-facing `TransportPreference.MOQ`
- `rust/lumina-ffi/src/moq_transport.rs` — viewer entry when MOQ is negotiated