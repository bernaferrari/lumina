# Transport architecture

How Lumina picks a wire protocol and which code to touch when adding one.

## Layers

| Layer | Type | Role |
|-------|------|------|
| **User** | `TransportPreference` | Settings + per-host override (`ConnectionProfile.preferredTransportOverride`) |
| **Policy** | `SessionTransportPolicy` | Relay coercion, `relayTransportWireName`, client caps for discover |
| **Profile** | `ConnectionProfile.preferredTransport` | **Protocol family only** (QUIC / VNC / RDP) — not user session transport |
| **Negotiation** | `TransportNegotiation` (Kotlin) | Single agreed `Capability.transport` before connect |
| **Registry** | `TransportRegistry` | Maps `TransportType` → engine, relay wire, FFI branch |
| **Engine** | `ProtocolEngineFactory` | `create(transport, caps)` |
| **FFI** | `lumina-ffi` | Uses **agreed** caps JSON from Kotlin (`initialize`); `connect()` dispatches QUIC / MOQ / WebRTC |

Rust `lumina_core::negotiate` remains for **host-side session manager** and tests; viewer path must send **final** agreed caps in JSON (see `LuminaProtocolEngine.initialize`).

## Composite sessions

### VNC / RDP + optional Lumina QUIC (files)

- **Viewport**: `VncProtocolEngine` / `RdpProtocolEngine` (`TransportType.VNC` / `RDP`).
- **Files / rich clipboard**: optional second connection via `VncFileChannel` → Lumina **QUIC** on `host:4433` (same machine, `resolveLuminaQuicAddress`).
- User does not pick this in Settings; it is automatic when the host runs the Lumina QUIC sidecar.


### MOQ composite (LAN, experimental)

Offered only in viewer developer mode; the host publishes only with an explicit `--moq-relay`.

- **Video**: MoQT subscriber/publisher via relay (`lumina-moq`, port **4443**).
- **Control**: Lumina QUIC on **4433** — viewer opens video+control streams; host with `--moq-relay` accepts **control only** (`moq_control.rs` / `connect_moq_viewer`).

See `docs/MOQ_SMOKE.md`, `shared/engine/.../vnc/VncFileChannel.kt`, and `docs/design/transport-preference.md`.

## Adding a transport (checklist)

1. `TransportType` + `TransportKind` (Rust) + relay JSON name in `TransportRegistry`
2. `TransportPreference` + `SessionTransportPolicy` if user-selectable
3. `TransportNegotiation.pickTransport` priority (if intersecting Lumina-native family)
4. `ConnectToHostUseCase` relay-only cap override if needed
5. `DefaultProtocolEngineFactory` (or registry `engineKind`)
6. `lumina-ffi` connect branch (`moq_transport.rs` for MoQT subscriber; QUIC in `connect()`)
7. `lumina-relay` + `host-agent` if relay-mediated
8. `app/web` if browser viewer
9. Tests: domain `TransportNegotiationTest`, `cargo test -p lumina-relay`

## Config

Session wire choice: **`AppSettings.transportPreference`** and optional **`ConnectionProfile.preferredTransportOverride`** only.

## Related

- `docs/design/transport-preference.md` — product behavior
- `docs/design/crd-parity.md` — CRD smoke / WAN
- `rust/lumina-moq/README.md` — MOQ roadmap