# Session transport (product)

**Architecture:** [transport-architecture.md](transport-architecture.md) — registry, negotiation, VNC composite, add-transport checklist.

- **Settings → Session transport**: `TransportPreference` in `AppSettings` (`AUTO`, `QUIC`, `WEBRTC`; experimental `MOQ` is offered only in developer mode; with developer mode off, a stored `MOQ` choice from settings, a per-computer override or `lumina.yaml` negotiates as `AUTO`, see `TransportPreference.availableIn`).
- **Per computer**: `ConnectionProfile.preferredTransportOverride` via `HomeViewModel.setSavedHostTransport`.
- **Policy**: `SessionTransportPolicy` + `TransportRegistry` (relay wire + engine kind).
- **Negotiation**: `TransportNegotiation` (Kotlin authoritative for viewer agreed caps in FFI JSON).
- **Relay**: `relayTransportWireName` on connect; `session_transports` for pending `agreedTransport`.
- **Host agent**: MOQ/QUIC pending skips WebRTC poll path.
- **Next**: moq-lite catalog; relay WAN QUIC discovery.