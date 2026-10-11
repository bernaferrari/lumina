# Architecture

Lumina shares an Omarchy computer with native desktop and mobile viewers. Kotlin
Multiplatform owns application state, UI and saved computers. Rust owns native
capture, media, encrypted transport and host permissions.

## Product path

1. `omarchy/` installs the user service and bar integration. The bar controls
   sharing, independent device pairing, revocation and deferred signed updates.
2. `rust/lumina-host-agent` loads its persistent certificate and encrypted trust
   store, checks prerequisites and opens the host listener.
3. `shared/connectivity` resolves the saved computer's endpoint.
4. `shared/engine` selects a `ProtocolEngine`; the native Omarchy engine crosses
   the UniFFI boundary into `rust/lumina-ffi`.
5. Authenticated control and video use separate channels. Omarchy workspace,
   window and application commands continue to work independently of video.
6. `shared/ui` presents the same session controls on desktop and mobile, with
   layouts adapted to pointer input, touch and available space.

The supported Linux release bundle uses CPU capture and software H.264 encoding.
Other builds expose additional platform capture and encoder implementations; an
encoder being compiled does not establish that it is reliable on every GPU.
Sunshine interoperability is a separate engine, rather than a prerequisite for
native Omarchy sessions. AV1, WebRTC, MoQ, VNC and RDP implementations exist, but
are not all equally qualified release paths.

## Module ownership

| Module | Responsibility |
| --- | --- |
| `shared/domain` | Models, persistent configuration, saved sessions and credential custody |
| `shared/connectivity` | Discovery, endpoint selection, relay registration and connection policy |
| `shared/engine` | Protocol adapters, media delivery and the Rust bridge |
| `shared/ui` | Compose navigation, screens, session controls and Orbit models |
| `shared/network` | Platform networking helpers |
| `shared/plugins` | Session extensions and their lifecycle |
| `app/eventlog` | Shared interaction logs and redacted diagnostics; Gradle module `shared:eventlog` |
| `app/desktop` | Compose desktop window, invitation routing and platform integration |
| `app/android` | Android application, permissions and host lifecycle |
| `app/ios/native` | SwiftUI navigation shell around shared Compose content |
| `app/web` | Optional browser viewer and its protocol adapters |
| `host-agent` | Kotlin host launcher; native host implementation is in Rust |

On iOS, system navigation owns Settings and Saved computers pages. Each page
explicitly owns and disposes its HomeViewModel. App-lock state is shared across
pages, remains in memory, and is invalidated on backgrounding or PIN changes.

## Native boundaries

| Rust module | Responsibility |
| --- | --- |
| `lumina-core` | Protocol records, authorization models and bounded file operations |
| `lumina-crypto` | Transport encryption and authenticated storage envelopes |
| `lumina-transport` | TLS/QUIC, WebRTC, control streams, flow control and transfers |
| `lumina-capture`, `lumina-encode`, `lumina-decode` | Platform media implementations |
| `lumina-ffi` | UniFFI API, native session ownership and delivery to Kotlin |
| `lumina-host-agent` | Host lifecycle and operation enforcement |
| `lumina-relay` | Signaling, authenticated enrollment, support codes and durable registry |
| `lumina-discovery` | Local service discovery |
| `lumina-sunshine`, `lumina-vnc`, `lumina-rdp` | Separate interoperability engines |
| `lumina-moq` | Optional transport experiment, still used by explicit MoQ builds |
| `lumina-web-gateway`, `lumina-vnc-gateway` | Optional browser bridges |
| `lumina-viewer` | Standalone developer viewer |

Standalone executables are outside the default Cargo member set. CI still checks
all workspace members. The browser bridges and MoQ cannot simply be deleted:
explicit adapters and developer scripts use them.

The host entry point delegates CLI definitions, trust custody, capture fanout,
viewer admission, control, input, clipboard and files to separate modules. Its
integration fixtures live in `main_tests.rs`. SessionViewModel delegates features
to `viewmodel/session/` controllers. High-frequency frames, metrics and pointer
positions use independent flows; pointer movement does not publish session state.

## Security boundaries

- Saved pairings pin the entire certificate fingerprint and use independent,
  revocable device credentials.
- Unpaired connection requests are opt-in. Their comparison code is derived from
  the live TLS exporter, not a grindable decimal certificate suffix. The owner
  compares 64 bits grouped for readability and chooses view-only or control.
- Ordinary approval never grants files or administrative operations. Effective
  permissions intersect host policy and the device's stored scopes. Tunnels also
  require the device's administrative permission.
- Incomplete TLS handshakes are bounded and accepted concurrently. Authentication
  has its own admission budget; authenticated viewers have separate session slots.
- Remote file operations reject hidden private state, application configuration,
  startup locations and protected descendants of folder transfers. Symlinks and
  bounded descriptor-based folder handling provide additional safeguards.
- Host trust is authenticated ciphertext with a private wrapping key. Legacy
  stores migrate atomically while retaining identities and device credentials.
- Credential envelopes identify their cipher. A failing registered Rust cipher
  does not silently switch encryption algorithms. Legacy formats are read only.
- Android excludes app data from backup and device transfer: Keystore keys cannot
  accompany copied data. A permanently unreadable wrapped key is retained for
  diagnosis and replaced; transient provider failures never replace it.

## Relay operation

New enrollment requires a verified OIDC identity or `RELAY_REGISTRATION_TOKEN` in
an Authorization bearer header. Existing devices refresh using their own token.
`RELAY_ALLOW_OPEN_REGISTRATION=1` is an explicit developer opt-in; the loopback
relay demo uses it. Do not enable it on a public relay.

Support codes are consumed with one atomic DELETE RETURNING statement. SQLite
calls run on a bounded blocking executor. The relay bounds concurrent requests,
request duration, address buckets and aggregate traffic. IPv6 clients share a
/64 rate budget; IPv4-mapped addresses share the corresponding IPv4 budget.
Database pool exhaustion returns an unavailable result rather than panicking.

## Release and verification

Linux updates use signed, versioned GitHub Release artifacts. Installation and
updates preserve identity and trust, wait for active sessions to finish, and keep
rollback evidence. macOS publishing remains gated until distribution signing and
notarization credentials are configured.

A private repository cannot serve anonymous public installations or public update
feeds. Public availability must be established before advertising those commands
as usable by everyone.

CI runs Rust state/memory checks, workspace tests and lint, shared Kotlin tests,
Android lint and release assembly, and isolated installer/packaging regressions.
Hardware acceptance and sustained-use results are separate evidence: fixture
scripts cannot prove capture stability, physical-device performance or shipping
readiness. See the release-specific acceptance reports for measured outcomes.
