# Session transport (QUIC / WebRTC / MOQ)

- **Settings → Session transport**: `TransportPreference` in `AppSettings` (`AUTO`, `QUIC`, `WEBRTC`, `MOQ`).
- **Per computer**: `ConnectionProfile.preferredTransportOverride` via `HomeViewModel.setSavedHostTransport`.
- **Policy**: `SessionTransportPolicy` in `shared/domain/.../SessionTransportPolicy.kt`.
- **Relay**: `relayTransportWireName` on connect; `session_transports` for pending `agreedTransport`.
- **Host agent**: MOQ/QUIC pending skips WebRTC poll path.
- **Next**: moq-lite catalog; relay WAN QUIC discovery.
