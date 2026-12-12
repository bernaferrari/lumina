# Lumina wire protocol and security design

This document describes the protocol **as the code implements it** at the time of
writing. Where a statement elsewhere (including code comments) disagrees with the
code, the code wins and the disagreement is listed in
[Known gaps and open questions](#known-gaps-and-open-questions). Every constant
names its symbol and file. Paths are relative to the repository root.

Related documents: [SECURITY.md](SECURITY.md) (policy summary),
[PAIRED_RELAY_PROTOCOL.md](PAIRED_RELAY_PROTOCOL.md) (relay endpoint rules),
[UNIFFI_CREDENTIAL_AEAD.md](UNIFFI_CREDENTIAL_AEAD.md) (client credential storage).

Byte order is little-endian unless stated otherwise. `||` is concatenation.
`b64` is standard base64 with padding; `b64url` is URL-safe base64 without padding.
`field(x)` is `u32 BE length(x) || x`.

## 1. Components and trust boundaries

| Role | Implementation | Listener / transport | Endpoint authority |
| --- | --- | --- | --- |
| Dedicated host | `rust/lumina-host-agent` (`direct_session.rs`, `stream_to_client`) | QUIC, default `0.0.0.0:4433` (`QuicConfig::default`, `rust/lumina-transport/src/quic.rs`); optional relay WebRTC (`relay_host.rs`) | Per-device credentials in the sealed trust store (`trust_store.rs`) |
| Embedded host (inside the apps) | `rust/lumina-ffi/src/host.rs`, `host/listener.rs`, `host/grants.rs` | QUIC; relay WebRTC | One owner invitation grant at a time (`HostGrantSnapshot`) |
| Browser host | `app/web/src/host.js` | Relay WebRTC only | One in-memory invitation credential (`createInvitation`) |
| Native viewer | `rust/lumina-ffi/src/session_api.rs`, `webrtc_transport.rs`, `access_api.rs`; Kotlin in `shared/` | QUIC (pinned) or relay WebRTC | Credential from a local pairing |
| Web viewer | `app/web/src/native-handshake.js`, `webrtc.js` | Relay WebRTC; local `lumina-web-gateway` | Credential from an invitation |
| Relay | `rust/lumina-relay` | HTTPS signaling, TURN credentials | None over endpoints (routing only) |

The dedicated host runs one control dispatcher, `run_control_loop`
(`rust/lumina-host-agent/src/control.rs`), for every transport. Transport differences
live behind `control_transport.rs`. The relay WebRTC path (`webrtc_control.rs`)
always disables power actions and VPN.

Two independent layers protect a native direct session:

1. **TLS 1.3 over QUIC** with a pinned self-signed host certificate. TLS
   authenticates the host to the viewer. There is no TLS client authentication.
2. **An inner post-quantum hybrid authenticated key exchange** (`X25519 + ML-KEM-768`,
   protocol version 1) on the control stream that proves both sides know the
   per-device credential and, for a viewer that holds a pin (`bound: true`), binds
   the outer TLS channel and proves the host holds its pinned certificate's key,
   followed by an inner ChaCha20-Poly1305 record layer for control and video.

Relay WebRTC sessions run over DTLS instead of the pinned TLS layer. Their DTLS
fingerprints travel through the relay, so the bound handshake binds both of
them and the host signs it with its pinned certificate's key: a viewer that holds
a pin authenticates the host on relay sessions as on direct ones (see
[section 5](#5-authenticated-session-handshake) and [section 10](#10-relay)).

## 2. Identities and certificate pinning

### Host identity

| Item | Value | Source |
| --- | --- | --- |
| Key type | ECDSA P-256 (rcgen `KeyPair::generate` default) | `generate_self_signed`, `rust/lumina-transport/src/tls.rs` |
| Certificate | Self-signed, CN `Lumina`, SAN DNS `lumina.local` | same |
| Dedicated host storage | `<identity_dir>/host-cert.der`, `<identity_dir>/host-key.der` (PKCS#8 DER); default `identity_dir` = `config/host-identity` | `main.rs`, `cli.rs` (`identity_dir`) |
| Key file mode | Created `0600` with `create_new`; `load_identity` refuses a key with any group/other bit | `write_identity`, `load_identity`, `tls.rs` |
| Embedded host | Fresh certificate on every `start_host` (`QuicServer::new`) | `rust/lumina-ffi/src/host.rs` |
| TLS | TLS 1.3 only, ring provider, ALPN `lumina/1`, client SNI `lumina.local` | `server_config_with_transport`, `client_config_from_cert_with_transport`, `QuicClient::connect` |

### Fingerprint and pin format

- Fingerprint: `SHA-256(certificate DER)`; printed as 64 lowercase hex characters
  (`cert_fingerprint_hex`, `rust/lumina-crypto/src/session.rs`).
- A pin is either the exact DER certificate or the raw 32-byte fingerprint. A pin of
  exactly 32 bytes is treated as a fingerprint; any other length is compared as the
  full DER (`TrustedCertVerifier::verify_server_cert`, `tls.rs`).
- The pinned verifier ignores chain, name, validity period and OCSP. It still checks
  the TLS 1.3 `CertificateVerify` signature with the ring algorithm set
  (`SIGNATURE_ALGS`).
- Kotlin keeps the pin from the invitation: the DER (v1 invitation) or the 32-byte
  fingerprint (v2) (`ParsedPairing.pin`,
  `shared/connectivity/src/commonMain/kotlin/com/lumina/connectivity/pairing/PairingImportCoordinator.kt`).
- The bound handshake checks the host against the same pin with the same rule
  (`HostPin`, `rust/lumina-transport/src/host_identity.rs`), on QUIC and on relay
  WebRTC. The host signs with the private key of the certificate its QUIC listener
  serves (`HostIdentity`).

### Viewer identity

Viewers have no asymmetric identity. A viewer is a `device_id` plus a symmetric
credential stored by the host:

- Dedicated host credential: `generate_device_credential` returns `b64(X25519
  public key of a fresh random secret)`, a 44-character string (`pairing_cli.rs`). The
  credential bytes used in the handshake are the UTF-8 bytes of that string.
- Embedded host credential: 64 lowercase hex characters of 32 random bytes
  (`random_hex`, `host/grants.rs`).
- Browser host credential: `b64` of 32 random bytes (`createInvitation`,
  `app/web/src/host.js`).

## 3. Pairing invitations

All formats carry the credential in clear. They are private files or QR codes.

### 3.1 Compact direct invitation (`lumina://pair`, "v2")

Written by `export_pairing_profile` (`pairing_cli.rs`) when no relay routing id is set:

```text
lumina://pair?n=<host name>&a=<host:port>&f=<b64url(SHA-256(cert DER))>&c=<credential>&d=<device id>&p=<comma-separated scopes>
```

Values are `application/x-www-form-urlencoded`. `f` is exactly 43 characters.
Exported scopes are `view`, `input`, `clipboard`, `file_transfer`, plus `app_launch`,
`theme` and `system` when the host enables them, plus `tunnels` only with
`--pairing-allow-tunnels` (`exported_pairing_scopes`, `pairing_companion_scopes`).

| Check | Host (`pairing_validation::verify`) | Kotlin (`PairingImportParser.parseCompact`) |
| --- | --- | --- |
| Duplicate keys | Rejected | Rejected, with an import error naming the field |
| Query length | Not bounded | At most 2048 characters |
| `f` | Must equal this host's fingerprint | Regex `[A-Za-z0-9_-]{43}`, 32 bytes |
| `c` | Must equal the stored credential of an `Active` record | 1..512 characters after trimming, no control characters |
| `d` | Must exist in the store; `legacy` and `anonymous` are never enrolled | Required; missing, empty, `legacy` or `anonymous` is an import error; at most 128 characters after trimming, no control characters |
| `p` | Required; must equal the stored scope list exactly (enrolment allows 1..16 entries, names unchecked) | At most 16 entries (`MAX_PAIRING_SCOPES`, like `MAX_SCOPES`); each mapped by `DeviceTrustPermission.fromScope` (host names, `system` to `SYSTEM_ACTIONS`, `admin` to `ADMINISTRATION`, older enum spellings) plus the host's `files` and `file_access` aliases; unknown names grant nothing, like `permissions_for_scopes`; at least one recognised scope; missing or empty defaults to `view` |
| Default port | n/a | 4433 |

`--check-pairing <file>` runs the host-side check (`pairing_cli.rs`).

### 3.2 Profile invitation (`lumina://host?data=`, "v1")

Written when a relay routing id is present: `lumina://host?data=` followed by
`b64url(JSON)`. JSON fields: `version` (1), `name`, `address`, `certificate`
(`b64` DER), `credential`, `deviceId`, `deviceName`, `permissions`, and optionally
`relayDeviceId` (9 digits), `relayUrl` (HTTPS, or loopback HTTP; checked by
`validate_pairing_relay`), `relayRoutingPassword`. Kotlin also accepts an optional
`expiresAtEpochMs` and rejects an expired invitation. Kotlin limits: link 16384
characters, `data` 12000 characters, JSON 9000 bytes, certificate DER 64..16384 bytes
(`PairingImportParser.parse`). Kotlin requires `deviceId` (missing, empty, `legacy`
or `anonymous` is an import error), applies the same scope rules as 3.1, and rejects
control characters in `credential`. A repeated JSON key keeps its last value in both
the host (`serde_json::Value`) and Kotlin.

### 3.3 Embedded owner invitation

`create_host_invitation(lifetime_seconds, permissions)` (`host/grants.rs`) returns JSON
`{deviceId:"owner-invitation", credential, certificate, permissions, expiresAtEpochMs}`.

- Lifetime 1..3600 s. Permissions: 1..4 of `view`, `input`, `clipboard`,
  `file_transfer`; `view` is mandatory.
- Creating a new invitation revokes the previous grant and closes its session
  (`revoke_grant_locked`).
- The host enforces a monotonic `Instant` deadline (`host_grant_is_current`).
  `expiresAtEpochMs` is advisory for the receiving UI.
- The grant is **reusable** until it expires, for **one viewer at a time**. A newly
  authenticated viewer replaces the current one only if that viewer has closed or
  has received no traffic for 4 s (`REPLACEMENT_LIVENESS_WINDOW`, twice the
  keep-alive interval), so another holder of the invitation cannot take over a
  connected viewer while the owner can still reconnect after a network drop.
  Otherwise the new viewer is refused before any video stream opens
  (`wait_for_viewer_place`, `host/listener.rs`).
- Connection setup runs beside the accept loop, at most 4 at once
  (`MAX_CONCURRENT_SETUPS`); later connections are refused until a slot frees, so
  a stalled peer delays no one.

### 3.4 Browser screen invitation

`https://<app origin>#code=<6 digits>&device=<9 digits>&key=<b64 32 bytes>[&relay=<origin>]`
(`BrowserScreenInvitationParser`,
`shared/connectivity/src/commonMain/kotlin/com/lumina/connectivity/pairing/BrowserScreenInvitation.kt`).
The credential is in the URL fragment. The browser host caps lifetime at 300 s
(`createInvitation`, `app/web/src/host.js`). The resulting pairing is view-only.

### One-time codes

No endpoint invitation format is single use. The relay's 6-digit support code is a
routing credential; the relay redeems it once (see [section 10](#10-relay)).

## 4. Ask to connect (unpaired access request)

The feature is off by default. The dedicated host enables it only when it runs with
both `--require-pairing` and `--ask-to-connect` (`access_request::configure`, `main.rs`).
The comparison value is a six-digit short authentication string (SAS) from a
commit-then-reveal exchange.

Code: `rust/lumina-crypto/src/access_sas.rs` (construction),
`rust/lumina-transport/src/access.rs` (wire exchange, both sides),
`rust/lumina-host-agent/src/access_request.rs` (admission and prompt),
`rust/lumina-ffi/src/access_api.rs` (`ComputerAccessRequest`, app API). Shared test
vectors: `shared/test-vectors/access-sas.json`.

### Flow

```text
viewer V                                                   host H
QUIC + TLS 1.3. V uses FirstContactVerifier: accepts any certificate, records it,
still checks the CertificateVerify signature.
V: n_v = 32 random bytes (non-zero), c = SHA-256(field(COMMIT_LABEL) || field(n_v))
kind 58 MSG_ACCESS_ASK    {version: 1, device_name, commitment: hex(c)}   ->  first control message
                                                                             admission (gate below)
                                                                             H: n_h = 32 random bytes
                                                     <-  kind 59 MSG_ACCESS_HOST_NONCE {version: 1, nonce: hex(n_h)}
V: reject n_h == 0 or n_h == n_v; compute code
kind 60 MSG_ACCESS_REVEAL {nonce: hex(n_v)}                               ->
                                                                             H: SHA-256(field(COMMIT_LABEL) || field(n_v)) == c (constant time),
                                                                                n_v != n_h, compute code, show prompt
                                                     <-  kind 57 MSG_ACCESS_DECISION (after the owner answers)
V: on grant, pins the recorded certificate, stores the credential, reconnects normally
```

All four messages are plaintext control frames protected only by the first-contact
TLS session. The inner handshake has not run. They belong to the pre-authentication
phase of the control channel ([section 7.1](#71-control-framing)): before
authentication only these kinds and `MSG_HANDSHAKE` are read or written, each at
most 16 KiB.

### Code derivation

```text
B       = TLS-Exporter(label "EXPORTER-Lumina-access-sas-v1", context "" (empty), 32 bytes)   // each side's own view
D       = SHA-256(field("Lumina access SAS v1 code") || field(B) || field(SHA-256(host cert DER))
                  || field(device_name as sent) || field(c) || field(n_v) || field(n_h))
code    = format("{:06}", u64_be(D[0..8]) mod 1_000_000)        // shown as "123 456"
```

| Constant | Value | Source |
| --- | --- | --- |
| `ACCESS_SAS_VERSION` | 1 | `access_sas.rs` |
| `ACCESS_NONCE_LEN` | 32 | same |
| `SECURITY_CODE_DIGITS` | 6 | same |
| `COMMIT_LABEL` | `Lumina access SAS v1 commitment` | same |
| `CODE_LABEL` | `Lumina access SAS v1 code` | same |
| Exporter label / context | `EXPORTER-Lumina-access-sas-v1` / empty | `QuicConnection::access_channel_binding`, `quic.rs` |
| `ACCESS_EXCHANGE_MAX_BYTES` | 1024 (ask, nonce, reveal payloads) | `rust/lumina-core/src/control.rs` |
| Decision payload maximum (viewer) | 16 KiB | `decision`, `access.rs` |
| `EXCHANGE_WAIT` | 10 s per step (viewer waits for the nonce, host waits for the reveal) | `access.rs` |
| `MAX_DEVICE_NAME_CHARS` | 64 | `access.rs` |
| Viewer connect and exchange budget | 15 s | `ComputerAccessRequest::ask` |
| Viewer wait for the decision | 70 s (`ANSWER_WAIT`) | `access_api.rs` |

The certificate in `D` is the one each side sees: the host's own, or the one the
viewer was shown. Under an active attack the two sides compute different `B` and
certificate hashes. The man in the middle must fix its nonce toward the viewer before
the viewer reveals, and must commit toward the host before the host sends its nonce,
so each attempt matches with probability 10^-6. `ViewerSas` and `HostSas` consume
themselves, so a connection yields at most one code.

### Refusals and aborts

| Condition | Host behaviour |
| --- | --- |
| Feature not configured | `MSG_ACCESS_DECISION` refusal |
| Legacy kind 56 `MSG_ACCESS_REQUEST` | Refused with an update message without parsing its payload; nothing is shown (`parse_ask`) |
| Version not 1, payload over 1024 bytes, name over 64 characters, bad hex, all-zero commitment | Refused (`parse_ask`) |
| Commitment already seen in the last 10 min | Refused (`REMEMBERED_COMMITMENTS` = 256, `COMMITMENT_MEMORY` = 10 min) |
| Reveal is not kind 60, too large or unreadable | `ExchangeFailure::Malformed`; refusal |
| Reveal does not open the commitment, or equals `n_h` | `ExchangeFailure::Mismatch`; refusal; the source enters the 30 s cool-down |
| Reveal times out or the device disconnects | `ExchangeFailure::Gone`; no reply |

The viewer never falls back to kind 56. Any reply other than kind 57 or 59 is
treated as an older host (`ask_on`). A mismatch between the two displayed codes is
detected only by the person at the host, who must decline.

### Host-side admission (`Gate::admit`, `access_request.rs`)

Admission runs after `parse_ask` and before the host sends its nonce.

| Rule | Value / constant |
| --- | --- |
| Prompts waiting at once | 3 (`MAX_PENDING`) |
| Prompts held per source (IPv4 address or IPv6 /64) and per claimed name | 1 each |
| Requests per minute, all sources | 12 (`MAX_PER_MINUTE`) |
| Requests per minute per source / per name | 3 / 3 (`MAX_PER_SOURCE_PER_MINUTE`, `MAX_PER_NAME_PER_MINUTE`) |
| Cool-down after a decline or a failed commitment, per source | 30 s (`DECLINED_COOL_DOWN`) |
| Answer window | 60 s (`ANSWER_WINDOW`) |
| Name shown | Control, bidirectional and invisible characters and `" \ < > & “ ”` removed, 48 characters, shown in quotes as unverified (`clean`, `prompt_title`) |

The connection also holds one pre-authentication budget slot
([section 12](#12-limits-and-admission-budgets)), not a viewer slot.

### Grants

Every prompt defaults to Decline. `Grant::scopes`:

| Choice | Scopes |
| --- | --- |
| Decline | none |
| View only | `view` |
| Full control | `view`, `input`, `clipboard` |
| Full control + files | `view`, `input`, `clipboard`, `file_transfer` |

The ceiling configured in `main.rs` is the same four scopes. Approval never grants
`app_launch`, `theme`, `system`, `admin` or `tunnels`. On approval `enroll` stores a
fresh credential with `device_id = "viewer-" + credential without / + =`.

Answers come from the Omarchy panel or `share answer` through
`<sharing>/access-question-<id>.json` and `access-answer-<id>.json`, where `<id>` is
16 random alphanumerics, or from a `notify-send` / `osascript` prompt. `<sharing>` is
the parent of the trust store's directory.

## 5. Authenticated session handshake

Implemented in `rust/lumina-crypto/src/handshake.rs`, `pq.rs`, `keys.rs` and the driver
`rust/lumina-transport/src/handshake.rs`. The same driver runs over QUIC control
streams and WebRTC control data channels (`HandshakeIo`). The browser implements the
same version 1 `X25519 + ML-KEM-768` handshake in `app/web/src/native-handshake.js`
and `app/web/src/ml-kem-768.js`.

### Messages

Each handshake message is one control frame of kind `MSG_HANDSHAKE` (18) whose
payload is JSON. Before the handshake, QUIC carries plaintext LMNC frames
([section 7.1](#71-control-framing)). Handshake payloads are read in the
pre-authentication phase (at most 16 KiB) and parsed under the shared JSON budget
(`parse_bounded_json`).

| Order | Sender | JSON |
| --- | --- | --- |
| 1 | viewer | `ClientHello {version: 1, pubkey: b64(32), random: b64(32), kem_pubkey: b64(1184), bound?: true}` |
| 2 | host | `ServerHello {version: 1, pubkey: b64(32), random: b64(32), kem_ciphertext: b64(1088), bound?: true}` (echoes `client.bound`) |
| 3 | viewer | `AuthProof {proof: b64(32)}` (client proof) |
| 4 | host | unbound: `AuthProof {proof}`; bound: `AuthProof {proof, certificate: b64(DER), signature_scheme: u16, signature: b64}`. Sent only after the client proof verifies |

`HANDSHAKE_VERSION = 1`, `HANDSHAKE_RANDOM_LEN = 32`. Both sides use fresh
ephemeral X25519 key pairs (`KeyPair::generate`, x25519-dalek `StaticSecret`),
and every handshake also performs a fresh ephemeral FIPS 203 ML-KEM-768 key
encapsulation (`MlKem768KeyPair::generate`, `encapsulate`, `decapsulate`): the
viewer sends its 1,184-byte encapsulation key (`kem_pubkey`) and the host replies
with a 1,088-byte ciphertext (`kem_ciphertext`). Both peers reject any version
other than `1` with `NegotiationFailed`.

Channel binding selection (`client_handshake_inner`, `server_handshake_inner`,
`rust/lumina-transport/src/handshake.rs`):

- A viewer that holds a host pin always sets `bound: true` and requires a bound
  reply carrying the pinned certificate and a valid signature. It never falls back
  to unbound. The native viewer pins on direct QUIC
  (`client_handshake_pinned`), relay WebRTC (`client_handshake_webrtc_pinned`) and
  the MoQ control stream.
- A viewer without a pin leaves `bound` false (omitted on the wire): a
  browser-screen pairing (its host is a web page) and the browser viewer
  (`app/web/src/native-handshake.js`). Both still run the full post-quantum hybrid
  `X25519 + ML-KEM-768` exchange.
- Hosts answer `bound` in kind. The dedicated host, the embedded host and their
  relay paths always have an identity; a host without one refuses `bound: true`
  with `NegotiationFailed`.

### Key schedule

```text
transcript_unbound = 0x01 || 0x00 || client_pub(32) || client_random(32) || kem_pubkey(1184)
                  || 0x01 || 0x00 || server_pub(32) || server_random(32) || kem_ciphertext(1088)          (2,404 bytes)
transcript_bound   = 0x01 || 0x01 || client_pub(32) || client_random(32) || kem_pubkey(1184)
                  || 0x01 || 0x01 || server_pub(32) || server_random(32) || kem_ciphertext(1088)
                  || channel(32) || SHA-256(host certificate DER)(32)                                     (2,468 bytes)

dh              = X25519(own_secret, peer_pub); rejected unless was_contributory()
pq_ss           = ML-KEM-768.Decaps(client_dk, kem_ciphertext)  // FIPS 203; host runs Encaps(kem_pubkey)
salt            = "lumina-v1/hybrid-x25519-mlkem768\0" || dh(32) || pq_ss(32)
PRK             = HKDF-Extract(salt, IKM = credential)          // HMAC-SHA256(salt, credential)
transcript_hash = SHA-256(transcript)                           // 32 bytes
K(label)        = HKDF-Expand(PRK, info = label || transcript_hash, L = 32)
K_auth          = K("lumina-v1/auth")
proof_role      = HMAC-SHA256(K_auth, transcript_hash || role)  role = "client" | "server"

channel (QUIC)   = TLS-Exporter(label "EXPORTER-Lumina-handshake-v1", context "" (empty), 32 bytes)
channel (WebRTC) = SHA-256(field("Lumina DTLS binding v1") || field(F(offer SDP)) || field(F(answer SDP)))
F(sdp)           = the a=fingerprint: values of that description, trimmed, lowercased,
                   sorted, deduplicated and joined with "\n"
host_signature   = Sign(host certificate key, "Lumina handshake v1 host signature\0" || transcript_bound)
```

Each side computes the channel binding and the certificate hash from its own
view: the host from its connection and its own certificate, the viewer from its
connection and its pin (a 32-byte pin is the hash; otherwise the hash of the
pinned DER). On WebRTC the viewer's offer and the host's answer are the
descriptions each side sent and received; the DTLS stack checks each peer's
certificate against the fingerprint in the remote description, so the binding
covers the real DTLS endpoints (`dtls_channel_binding`,
`rust/lumina-transport/src/webrtc/mod.rs`). The viewer checks that the certificate in
message 4 matches its pin and verifies the signature with the certificate's
public key, restricted to ECDSA P-256 SHA-256, ECDSA P-384 SHA-384 and Ed25519
(`HostPin::verify`, `rust/lumina-transport/src/host_identity.rs`). The host signs
only after the client proof verified, so an unauthenticated peer never obtains a
signature.

`SessionSecret::derive_hybrid` (`keys.rs`) rejects a low-order X25519 peer key
(all-zero shared secret), and ML-KEM-768 encapsulation validates the peer's
1,184-byte encapsulation key per FIPS 203 §7.2 before encapsulating. Because both
`dh` and `pq_ss` are hashed together with the domain-separated combiner context
`"lumina-v1/hybrid-x25519-mlkem768\0"` into the HKDF salt, session keys remain
confidential against harvest-now-decrypt-later adversaries as long as either
X25519 or ML-KEM-768 holds. Hashing the canonical transcript with SHA-256 before
`HKDF-Expand` keeps the HKDF `info` parameter compact (under 64 bytes), ensuring
compatibility with WebCrypto/OpenSSL HKDF implementations as well as `ring`.

| Label (exact bytes) | Constant | Use |
| --- | --- | --- |
| `lumina-v1/ctrl/c2s` | `LABEL_CTRL_C2S` | viewer-to-host control records |
| `lumina-v1/ctrl/s2c` | `LABEL_CTRL_S2C` | host-to-viewer control records |
| `lumina-v1/video/s2c` | `LABEL_VIDEO_S2C` | host-to-viewer video records |
| `lumina-v1/auth` | `LABEL_AUTH` | proof key |

Audio has no label of its own: audio frames are control records under the
control keys.

Proof verification uses `ring::hmac::verify` (constant time). The host tries each
active credential in turn (at most 256, `server_handshake_inner`) and accepts the
first whose derived client proof verifies. It does not say which candidate failed.
On success it returns the matching `credential_id`, which `authenticate_direct_control`
(`direct_session.rs`) maps back to the admitted grant. The grant is re-read and checked again
before session intent.

Control AEAD keys are installed after message 4 is sent (host) or verified (viewer).
Message 4 itself is plaintext. WebRTC installs control keys once only.

### What the transcript binds

Every handshake binds both ephemeral X25519 keys, both nonces, the ML-KEM-768
encapsulation key and ciphertext, the `bound` flag, and through the credential in
HKDF-Extract the viewer's pairing. A bound handshake (`bound: true`) additionally
binds the outer channel (the TLS exporter, which covers the TLS session and its
ALPN, or both DTLS fingerprints) and the host certificate the viewer pinned. A
relay that splices two channels gives the sides different transcripts and no proof
verifies; a credential holder without the pinned key cannot produce the host
signature. The transcript does not include the `device_id` (the host identifies
the device by the credential that verifies) or the session intent, which follows
under the derived control keys.

An unbound handshake (`bound: false`) omits the outer channel and host-certificate
bindings. On direct QUIC the TLS pin still authenticates the host; on relay WebRTC
an unbound peer authenticates the host by the credential alone (see
[Known gaps](#known-gaps-and-open-questions)).

### Timeouts

| Step | Value | Where |
| --- | --- | --- |
| TLS handshake on the host | 5 s; at most 64 in flight, 8 per source; stateless Retry first | `QuicServer::accept`, `MAX_PENDING_HANDSHAKES`, `MAX_HANDSHAKES_PER_SOURCE`, `quic.rs` |
| Host waits for the viewer's control stream | 3 s | `stream_to_client`, `direct_session.rs` |
| Host waits for the first control message | 3 s | same |
| Host waits for `ClientHello` | 3 s | `server_handshake_inner` |
| Whole handshake, each side | 10 s (`HANDSHAKE_TIMEOUT`) | `rust/lumina-transport/src/handshake.rs` |
| Direct host authentication budget | 8 s | `stream_to_client` |
| Relay host inner handshake | at most 5 s, after a 45 s pre-auth window (`PRE_AUTH_TIMEOUT`) | `relay_host.rs` |
| Session intent ACK / request | 3 s | `session_intent.rs` |

An `Auth` failure closes the QUIC connection with application code
`AUTHENTICATION_CLOSE_CODE = 0x4c554d41` (`quic.rs`); the viewer maps it to
"pairing required".

### Session intent

After authentication the viewer sends `MSG_SESSION_OPEN` (48) and the host answers
`MSG_SESSION_OPEN_ACK` (49), both on the encrypted control channel
(`rust/lumina-transport/src/session_intent.rs`). `SESSION_PROTOCOL_VERSION = 1`,
payload at most 8 KiB (`SESSION_INTENT_MAX_BYTES`), at most 8 features of at most 32
characters. Features: `video`, `control_only`, `codec_report`, `video_profile`,
`remote_cursor`, `companion_deflate_v1`, `video_receipts_v1`,
`video_datagrams_fec_v1`, `file_transfer_status_v1`. An extension can be enabled only
on an authenticated, unsplit control stream (`ControlStream::enable_*`).

## 6. Record layer

`rust/lumina-crypto/src/cipher.rs`.

| Field | Size | Notes |
| --- | --- | --- |
| nonce | 12 | `00 00 00 00 || u64 LE counter`, sent in clear |
| ciphertext | n | ChaCha20 (RFC 8439) |
| tag | 16 | Poly1305 |

- Each key has its own `Encryptor` counter starting at 0. `Encryptor` is not `Clone`.
  At `u64::MAX` it fails closed. **There is no rekeying.** A new session runs a new
  handshake.
- `Decryptor` (strict) rejects any record whose counter is not greater than the
  highest counter it has accepted. Gaps are allowed. A record that fails
  authentication does not advance the counter. This is the replay policy for QUIC
  control, QUIC video (stream and datagram), WebRTC control and WebRTC video.
- `decrypt_packet_unchecked` has no replay check. Only MoQ uses it.
- Minimum record: 29 bytes for control (`MIN_RECORD_LEN`) and video
  (`decrypt_video_packet`).
- Control records have empty AAD. Video records use the 25-byte video header as AAD
  ([section 7.3](#73-video)).

## 7. Channels

### 7.1 Control framing

Control frame (`ControlMessage::encode` / `decode`, `rust/lumina-core/src/control.rs`):

| Offset | Size | Field |
| --- | --- | --- |
| 0 | 4 | magic `LMNC` (`CONTROL_MAGIC`) |
| 4 | 1 | kind |
| 5 | 4 | payload length, u32 LE, at most 4 MiB (`MAX_CONTROL_PAYLOAD_BYTES`) |
| 9 | n | payload; trailing bytes are rejected |

Transport framing:

| Transport | Before the handshake | After the handshake |
| --- | --- | --- |
| QUIC bi-stream (`ControlStream`, `quic.rs`) | the raw control frame | `u32 LE record length || record`; record length at most 4 MiB + 29 |
| WebRTC data channel `lumina-control` (`webrtc.rs`) | one control frame per message | one record per message; at most 64 KiB (`MAX_SCTP_MESSAGE_SIZE`) |

- The two phases have separate kind spaces (`ControlPhase`,
  `rust/lumina-core/src/control.rs`). Before authentication only `MSG_HANDSHAKE`
  (18) and the ask-to-connect kinds 56 to 60 exist, at most 16 KiB
  (`MAX_PRE_AUTH_PAYLOAD_BYTES`), checked from the frame header before the payload
  is buffered. After authentication kinds 18, 59 and 60 are refused, and 56, 57
  and 58 carry their authenticated meanings. The phase is the control channel's
  crypto state, and both rules apply when reading and when writing, on QUIC
  (`recv_control_message`, `write_control_record`) and WebRTC (`recv_control`,
  `send_control`). A frame is therefore never read under the other phase's meaning.
- Payload JSON is parsed with depth 64, 65536 nodes and 4096 items per collection
  (`MAX_JSON_DEPTH`, `MAX_JSON_NODES`, `MAX_JSON_COLLECTION_ITEMS`), including input
  and handshake messages. Access exchange payloads are capped at 1024 bytes before
  parsing.
- QUIC writes have a 3 s deadline (`CONTROL_WRITE_TIMEOUT`). A partial write resets
  the stream. One writer task serializes all sends so nonces leave in order
  (`split_sender`); queue capacity 64. WebRTC `send_control` has the same 3 s
  deadline (`CONTROL_WRITE_TIMEOUT`, `webrtc.rs`); a stalled write retires the
  connection.
- Host audio uses a separate drop-oldest queue of 32 frames (`DEMOTED_QUEUE_CAPACITY`)
  with a 3 s write bound (`AUDIO_WRITE_TIMEOUT`).
- `companion_deflate_v1`: a `MSG_COMPANION_RESPONSE` of at least 32 KiB may be sent
  as kind 55 with payload `u32 LE original length || zlib`. It is compressed before
  sealing and expanded only after authentication, at most 4 MiB, with an exact
  length check (`rust/lumina-transport/src/control_compression.rs`).

### 7.2 Control kinds

Constants are in `rust/lumina-core/src/control.rs` unless noted. "Gate" is the
dedicated host's check in `run_control_loop` / `handle_control_message`
(`rust/lumina-host-agent/src/control.rs`). The embedded host
(`rust/lumina-ffi/src/host.rs`) maps each kind to a scope and ends the session on any
kind it does not know.

| Kind | Constant | Direction | Gate |
| --- | --- | --- | --- |
| 1 | `MSG_CLIPBOARD` | both | `clipboard` |
| 2 | `MSG_FILE_START` | viewer to host | `files` |
| 3 | `MSG_FILE_CHUNK` | both | `files` |
| 4 | `MSG_FILE_ACK` | both | none (own transfers only) |
| 5 / 6 | `MSG_LIST_DISPLAYS` / `MSG_DISPLAY_LIST` | request / reply | `view` |
| 7 | `MSG_SELECT_DISPLAY` | viewer to host | `view` and control lease |
| 8 / 9 | `MSG_COLLAB_CURSOR` / `MSG_COLLAB_PARTICIPANT` | both | none (echoed) |
| 10 | `MSG_AUDIO_FRAME` | both | `input` for viewer-to-host playback, dropped otherwise; the embedded host never plays viewer audio |
| 11 | `MSG_VIEWER_VIDEO` | viewer to host | none (logged only) |
| 12 | `MSG_STREAM_CONFIG` | viewer to host | `view`, lease unless viewer-owned |
| 13 | `MSG_INPUT` | viewer to host | `input` and control lease |
| 14 | retired | | |
| 15 / 16 | `MSG_LIST_DIR` / `MSG_DIR_LIST` | request / reply | `files` (file actor) |
| 17 | `MSG_FILE_DOWNLOAD_REQUEST` | viewer to host | `files` |
| 18 | `MSG_HANDSHAKE` | both | before authentication only |
| 20 | `MSG_CHAT` | both | none (size logged) |
| 21 | retired | | |
| 22 | `MSG_SWITCH_SIDES` | both | not handled by the dedicated host; `input` on the embedded host |
| 23 | `MSG_SET_SCROLL_DIR` | viewer to host | `input` and control lease |
| 24 | `MSG_VIEWER_WAITING` | reserved | nothing emits it |
| 25 / 26 | `MSG_PERMISSION_REQUEST` / `MSG_PERMISSION_RESPONSE` | | not dispatched |
| 30 / 31 | `MSG_VPN_START` / `MSG_VPN_STOP` | viewer to host | `admin`, `--enable-vpn`, QUIC only |
| 40 | `MSG_SESSION_TRANSFER` | viewer to host | `view`; validated (`SessionTransferPayload::validate`), then written to the audit log |
| 41 / 42 | `MSG_TRANSFER_ACCEPT` / `MSG_TRANSFER_DECLINE` | | not dispatched |
| 48 / 49 | `MSG_SESSION_OPEN` / `MSG_SESSION_OPEN_ACK` | | after authentication |
| 50 / 51 | `MSG_COMPANION_REQUEST` / `MSG_COMPANION_RESPONSE` | | per action policy and lease |
| 52 | `MSG_DESKTOP_IDLE` | host to viewer | |
| 53 | `MSG_REQUEST_KEYFRAME` | viewer to host | `view`, empty payload |
| 54 | `MSG_REMOTE_CURSOR` | host to viewer | feature `remote_cursor` |
| 55 | `MSG_COMPANION_RESPONSE_DEFLATE` | host to viewer | feature `companion_deflate_v1` |
| 56 | `MSG_ACCESS_REQUEST` (legacy) | viewer to host | pre-authentication phase only; always refused, payload not parsed |
| 56 | `MSG_FILE_CANCEL` (`control/file_status.rs`) | both | authenticated phase only |
| 57 | `MSG_ACCESS_DECISION` | host to viewer | pre-authentication phase only |
| 57 | `MSG_FOLDER_REQUEST` (`control/folder_status.rs`, Unix) | viewer to host | authenticated phase only, `files` |
| 58 | `MSG_ACCESS_ASK` | viewer to host | pre-authentication phase only |
| 58 | `MSG_FOLDER_RESPONSE` (`control/folder_status.rs`, Unix) | host to viewer | authenticated phase only |
| 59 | `MSG_ACCESS_HOST_NONCE` | host to viewer | pre-authentication phase only |
| 60 | `MSG_ACCESS_REVEAL` | viewer to host | pre-authentication phase only |
| 100 | `MSG_POWER_ACTION` | viewer to host | `admin`, `--allow-power-actions`, confirmation |

Kinds 56, 57 and 58 have one meaning per phase. Every receiver and sender
enforces the phase of each frame ([section 7.1](#71-control-framing)), so no
dispatcher sees a frame of the other phase.

`MSG_SESSION_TRANSFER` payloads are at most 8 KiB (`SESSION_TRANSFER_MAX_BYTES`):
a transfer id of `[A-Za-z0-9._-]`, at most 256 bytes; device names of at most 128
characters without control, bidi or invisible format characters; a note of at most
1024 characters.

Companion requests (`rust/lumina-core/src/companion.rs`) are at most 4096 bytes
(`COMPANION_MAX_REQUEST_BYTES`). Mutations are deduplicated per session by request id
for 30 s, at most 32 entries (`REPLAY_TTL_MILLIS`, `MAX_REPLAY_ENTRIES`,
`rust/lumina-host-agent/src/companion_replay.rs`). The control lease TTL is
1..30 s, default 10 s (`COMPANION_LEASE_*_TTL_MILLIS`).

### 7.3 Video

Video packet (`VideoPacket`, `rust/lumina-core/src/protocol.rs`). The 25-byte header
is also the AEAD associated data (`authenticated_header`):

| Offset | Size | Field |
| --- | --- | --- |
| 0 | 4 | magic `LMN1` |
| 4 | 1 | flags: bit 0 keyframe, bit 1 encrypted; other bits rejected |
| 5 | 8 | timestamp, microseconds, u64 LE |
| 13 | 4 | width, u32 LE |
| 17 | 4 | height, u32 LE |
| 21 | 4 | wire payload length, u32 LE, at most 8 MiB (`MAX_VIDEO_PAYLOAD_BYTES`) |
| 25 | n | `[MoQ salt prefix] || nonce || ciphertext || tag` |

The encrypted flag is set before sealing. The receiver requires it and at least 29
payload bytes (`decrypt_video_packet`, `rust/lumina-crypto/src/session.rs`). The key is
`K("lumina-v1/video/s2c")` with one `Encryptor` per session, created once in
`stream_to_client` (`direct_session.rs`) and in the embedded host session (`host/listener.rs`).
A video write that blocks for 10 s resets the stream (`VIDEO_WRITE_TIMEOUT`, `quic.rs`).

Delivery modes:

| Mode | Wire | Code |
| --- | --- | --- |
| Reliable QUIC (default) | One bi-stream opened by the host after session intent; encoded packets back to back | `VideoStream`, `quic.rs` |
| Reliable receipts (`video_receipts_v1`) | Viewer writes `LURC || u64 LE frames received` (12 bytes) per frame; outstanding frames `clamp(ceil(rtt_s * fps) + 1, 2, 12)`; 5 s stall limit | `video_receipts.rs` |
| QUIC datagrams with FEC (`video_datagrams_fec_v1`, host opt-in `--experimental-video-datagrams`) | Stream preface `LVF1`; datagrams below; viewer receipts `LVFA || u64 LE sequence || u8 recovery` (13 bytes) on the stream | `datagram_video.rs`, `frame_datagrams.rs` |
| WebRTC `lumina-video` channel | Packets up to 60 KiB verbatim; larger ones as `LMF1 || u32 LE total || u16 LE chunk || u8 flags (0x01 final) || data` | `video_fragment.rs` |

Datagram header (24 bytes, `frame_datagrams.rs`):

| Offset | Size | Field |
| --- | --- | --- |
| 0 | 4 | magic `LVF1` |
| 4 | 8 | frame sequence, u64 LE |
| 12 | 4 | encoded `VideoPacket` length, u32 LE |
| 16 | 2 | block index, u16 LE |
| 18 | 2 | shard size (512..1176, multiple of 64), u16 LE |
| 20 | 1 | original shards in block (at most 16, `DATA_SHARDS`) |
| 21 | 1 | repair shards = ceil(originals / 4) (Reed-Solomon) |
| 22 | 1 | shard index |
| 23 | 1 | keyframe 0/1 |

The reassembler holds at most 4 frames and 16 MiB, with deadlines of 35 ms (frame)
and 120 ms (keyframe). It delivers frames in sequence. Datagram headers and receipts
are protected by QUIC TLS only; the packet inside is inner-AEAD protected.

Keyframes: `MSG_REQUEST_KEYFRAME` (53) or a datagram receipt with recovery set raises
a coalesced IDR request (`stream_runtime.rs`, `capture_worker.rs`). There is no
host-side cooldown.

### 7.4 Input and audio

- Input is JSON in `MSG_INPUT` (13) on the encrypted control channel, parsed as an
  untyped value under the JSON budget (`input_injection.rs`). Types handled by the
  dedicated host: `mouse_move`, `mouse_button`, `mouse_scroll`, `key`, `text`,
  `paste_text`. Text is at most 16 KiB (`MAX_TEXT_BYTES`). Input is not
  rate-limited; the injector queue is bounded.
- `lumina_core::input_wire` defines a strict typed schema (`ClientInputEvent`, with
  `touch` and `stylus` too) and vectors in `shared/test-vectors/input-wire.json`.
  It is used by tests and fuzzing, not by the host's parser.
- Audio is JSON `MSG_AUDIO_FRAME` (10) on the control channel, so it uses the control
  keys. Host to viewer: Opus 48 kHz stereo, 20 ms frames (`lumina-encode/src/audio.rs`).
  The dedicated host plays viewer audio only for sessions with `input`
  (`handle_control_message`, `rust/lumina-host-agent/src/control.rs`). No datagrams
  are used for input or audio.

### 7.5 TCP tunnels

Tunnels need the host flag `--allow-tunnels` **and** the device scope `tunnels`
(`TUNNELS_SCOPE`, `rust/lumina-host-agent/src/trust_store.rs`). Pairings get that
scope only with `--pairing-allow-tunnels`; ask-to-connect never grants it. Each new
stream re-checks the live grant (`tunnel_open_permitted`). Each tunnel is a
viewer-opened QUIC bi-stream with header
`0x54 || u16 BE host length (1..255) || host UTF-8 || u16 BE port`, then raw bytes
(`rust/lumina-core/src/tunnel.rs`, `run_tunnel_acceptor` in `quic.rs`). Tunnels are
protected by QUIC TLS only, with no inner AEAD.

Each stream runs in its own task (`TunnelLimits`): the header must arrive within
5 s, resolving and dialing take at most 10 s, and at most 16 tunnels are open per
connection, counting streams still sending their header. The target is checked
after name resolution, against every resolved address: without `--tunnel-allow`
only this host's loopback (`127.0.0.0/8`, `::1`, IPv4-mapped loopback) is
reachable; each `--tunnel-allow` entry (an address or CIDR range with an optional
port, for example `10.0.0.0/8`, `192.168.1.5:22`, `[fd00::/8]:443`) adds a range
(`TunnelPolicy`, `rust/lumina-host-agent/src/tunnel_policy.rs`). Refused streams
are stopped and reset with `TUNNEL_REFUSED` (`0x4c555401`).

### 7.6 MoQ

The dedicated host accepts `--moq-relay` only in anonymous loopback development
(`anonymous_development_allowed`, `pairing_cli.rs`), and then publishes with an empty
credential, so video is unencrypted. The apps ignore a stored MoQ preference unless
developer mode is on (`TransportPreference.availableIn`,
`shared/domain/src/commonMain/kotlin/com/lumina/domain/model/TransportPreference.kt`;
`SessionTransportPolicy.effectivePreference`).

```text
pw_key  = HKDF-SHA256(salt = "lumina-pw-v1", IKM = credential, info = "lumina-v1/video/s2c")
key     = HKDF-SHA256(salt = "lumina-moq-session-v1" || session_salt(32), IKM = pw_key, info = "lumina-v1/video/s2c")
payload = "LMS1" || session_salt(32) || nonce || ciphertext || tag
```

(`salted_password_video_key`, `moq_salt_prefix`, `rust/lumina-crypto/src/keys.rs`.)
The receiver drops unsalted payloads and uses unordered decryption without replay
protection (`rust/lumina-ffi/src/moq_transport.rs`). There is no forward secrecy and
no password stretching. MoQ control-only sessions (`moq_control.rs`) run the same
bound handshake as a direct session on their control stream before any other
traffic, take a viewer slot only afterwards, are served with the host policy
intersected with the admitted grant's scopes, and are supervised for revocation.

## 8. Authorization

Device scopes map to host permissions in `permissions_for_scopes`
(`rust/lumina-host-agent/src/control.rs`): `view`, `input`, `clipboard`,
`file_transfer` (aliases `files`, `file_access`), `app_launch`, `theme`, `system`,
`admin`. `tunnels` is checked separately ([section 7.5](#75-tcp-tunnels)). Session
permissions are `host flags AND device scopes AND availability`
(`effective_permissions`), computed once at admission.

Revocation is enforced by `run_trust_supervisor` (`direct_session.rs`). Every 1 s
(`TRUST_CHECK_INTERVAL`) it re-reads the trust store. It closes the connection with
`AUTHENTICATION_CLOSE_CODE` when the admitted grant's credential, scopes or status
changes, or when the store has not been read successfully for 5 s
(`TRUST_FRESHNESS_GRACE`, `trust_store.rs`). Admission refuses any unreadable
configured store. The relay host re-checks trust every 250 ms (`relay_host.rs`).

Anonymous development mode (empty credential, no store) is allowed only on a loopback
bind without `--require-pairing` and with an empty store
(`anonymous_development_allowed`). It stops permanently once any device is enrolled
(`LiveTrustState`).

## 9. At-rest storage

### 9.1 Host trust store

`rust/lumina-host-agent/src/trust_store.rs`, `trust_key.rs`. Default path
`config/host-identity/device-trust.json` (`cli.rs`).

| Item | Format |
| --- | --- |
| File | `lumina-trust:v3:<source>:<key id>:` followed by `b64(nonce(12) || ChaCha20-Poly1305 ciphertext || tag)` (`V3_PREFIX`, `write_state_atomic`) |
| AAD | The whole header up to and including the last `:` (`seal_with_aad`, `rust/lumina-crypto/src/vault.rs`), so the record cannot be relabelled to another key |
| `<source>` | `keychain`, `secret-service` or `file` (`KeySource`) |
| `<key id>` | 32 hex characters from 16 random bytes (`valid_id`) |
| Wrapping key | 32 random bytes from `vault::generate_key` |
| Key storage | macOS login Keychain (service `dev.lumina.host.device-trust`, account = key id); Linux Secret Service default collection (attributes `application=lumina`, `purpose=device-trust-key`, `key-id`); otherwise a `0600` file `<id>.key` in a `0700` directory separate from the store, default `$XDG_DATA_HOME/lumina/trust-keys` (`default_key_dir`). `LUMINA_TRUST_KEY_STORE=file` forces the file; `LUMINA_TRUST_KEY_DIR` overrides the directory. OS calls time out after 20 s (`OS_STORE_TIMEOUT`) |
| Plaintext | `{schema: 1, revision: u64, host_certificate_b64, devices: {id: TrustedDevice}}` (`CURRENT_SCHEMA`) |
| Record | `device_id`, `display_name`, `credential`, `scopes` (1..16, `MAX_SCOPES`), `credential_version` (at least 1), `status` (`active` / `revoked`), timestamps |
| Binding | `host_certificate_b64` must equal the running host certificate, otherwise the store fails closed (`validate_candidate_identity`) |
| Writes | Write `<path>.tmp` (`0600`, `create_new`), fsync, rename; directory `0700`; all reads and writes hold an exclusive lock on `<path>.lock` (`lock_store`) |
| Failure | A store whose key is missing or wrong is reported and left untouched, never reset |
| Recovery | If the primary file is missing, a valid same-host `.tmp` is promoted; a present but corrupt primary fails closed (`read_state_with_recovery_locked`) |
| Migration | `lumina-trust:v2:` (no AAD, sibling `.key`) and plaintext JSON are read once, rewritten as v3, and the v2 key file is deleted (`retire_legacy_key`), only while the store has no revision anchor. The reserved `legacy` and `anonymous` ids never authenticate (`resolve_active`) |
| Rollback | Every committed write records its `revision` as the store's anchor next to the wrapping key: the Keychain or Secret Service entry `anchor-<hex of the first 16 bytes of SHA-256(absolute store path)>`, or `<that name>.anchor` in the key directory, holding `LTA1 \|\| u64 LE revision \|\| zeros` (`store_anchor`, `rust/lumina-host-agent/src/trust_key.rs`). The running host also keeps the highest revision it has read. A store with a lower revision, or a v2 or plaintext store once an anchor exists, is refused and left untouched. A store written before anchors existed is anchored on its first read; a store created where an anchored one was removed starts above the anchor (`enforce_revision_anchor`, `next_fresh_revision`) |
| Limits | 256 records, id and name 128 bytes, credential 4096 bytes (`MAX_RECORDS`, `MAX_ID_LEN`, `MAX_NAME_LEN`, `MAX_CREDENTIAL_LEN`) |

The host also refuses remote file access to its identity directory, trust store and
side files, trust-key directory, sharing state, relay credentials, pairing exports
and audit log (`private_paths::protect_host_path`,
`rust/lumina-host-agent/src/private_paths.rs`). Credentials are stored for
comparison, not hashed. Rollback protection is as strong as the key store that
holds the anchor: a process that can write both the store and its key location can
still lower the anchor (see [Non-goals](#non-goals)).

### 9.2 Client credential vault

`SecretCipher` (`shared/domain/src/commonMain/kotlin/com/lumina/domain/security/SecretCipher.kt`):

| Prefix | Meaning |
| --- | --- |
| `lfc2:chacha20:` | `b64(nonce(12) || ChaCha20-Poly1305)` through Rust `secret_seal` (`rust/lumina-ffi/src/secret.rs`); written when the Rust backend is bound |
| `lfc2:aesgcm:` | JVM fallback, AES-256-GCM, 12-byte IV |
| `lfc1:` | read-only legacy |

Device keys: desktop random 32 bytes at `~/.lumina/credential.key`; Android Keystore
wrapping; iOS this-device-only Keychain (see [SECURITY.md](SECURITY.md)).

### 9.3 Logs

Lumina's own log statements are meant to omit credentials, tokens, pairing links and
remote free text; trust records have redacting `Debug` implementations
(`TrustedDevice`, `TrustedCredential`). Secrets are printed only on explicit request
to stdout. See "Logs and diagnostics" in [SECURITY.md](SECURITY.md).
`MSG_SESSION_TRANSFER` needs `view`; its validated device names and transfer id are
written to the audit log (`audit::record_session_transfer`), and its free-text note
only as `has_message`.

## 10. Relay

The relay (`rust/lumina-relay`) brokers HTTPS registration, sessions, WebRTC signaling
(offer, answer, up to 64 ICE candidates per room) and TURN credentials. Endpoint rules
are in [PAIRED_RELAY_PROTOCOL.md](PAIRED_RELAY_PROTOCOL.md). Verified properties:

- Device id: 9 random digits. Routing password: 12 alphanumeric characters, stored as
  `scrypt$<logN>$<b64 salt16>$<b64 dk32>` with N = 2^14, r = 8, p = 1
  (`rust/lumina-relay/src/auth.rs`). Tokens are UUIDv4. Device, session and transfer
  tokens and TOTP secrets are sealed with ChaCha20-Poly1305 (`lfsec:v1:`, no AAD)
  under `RELAY_STATE_KEY` or a `0600` sidecar key (`store.rs`). Support codes are
  stored in plaintext.
- The relay sees the routing password, all tokens, SDP (including DTLS fingerprints),
  ICE candidates and addresses. A native viewer that holds a pin runs the bound
  handshake ([section 5](#5-authenticated-session-handshake)): it binds both DTLS
  fingerprints as signalled and checks the host's signature against its pinned
  certificate (`webrtc_connect_viewer_for`, `rust/lumina-ffi/src/webrtc_transport.rs`;
  `client_handshake_webrtc_pinned`). A relay that substitutes a fingerprint to sit
  in the middle breaks every proof, and a holder of the pairing credential without
  the host's key cannot impersonate the host. A pin file that cannot be read fails
  closed; only a pairing without a host identity (a browser screen, empty path) runs
  the unbound mode (`bound: false`).
- Confidentiality and integrity rest on the inner handshake with the local pairing
  credential. The viewer refuses an empty credential (`AuthFailed`).
- Every session has two bearer tokens: a viewer token, returned to whoever opened
  the session (connect, support-connect, API create, queue promotion, accepted
  handoff), and a host token, returned only by the device-authenticated
  `GET /v1/devices/pending` as `sessionToken` (`session_host_tokens`,
  `sessions.host_token`). `POST /v1/webrtc/signal` takes the side from the token:
  only the viewer writes `offer`, only the host writes `answer`
  (`403 signal_role_forbidden`), each at most once (an identical re-post is
  accepted, otherwise `409 signal_already_set`); ICE entries are stamped `viewer` or
  `host` from the token. There is no renegotiation path. Only the viewer token may
  transfer a session (`webrtc_routes.rs`, `session_routes.rs`).
- The host polls `GET /v1/devices/pending` every 2 s (backing off to 60 s). Each
  envelope is at most 256 KiB; the host serves the first 128 sessions of a longer
  list and logs the overflow once, with at most 8 connecting at once
  (`MAX_PENDING_RESPONSE_BYTES`, `MAX_PENDING_SESSIONS`, `MAX_CONNECTING_SESSIONS`,
  `relay_host.rs`). The relay keeps at most 32 open sessions per device
  (`MAX_SESSIONS_PER_DEVICE`, `429 device_session_cap`). A session has at most one
  pending handoff, and a handoff's session cannot be handed on before it is
  accepted (`409 transfer_pending`). The host never calls `/v1/devices/heartbeat`.
- `?rotate_password=true` on `/v1/devices/connect` requires the device owner token
  (`Authorization: Bearer`); otherwise `403 rotation_requires_owner`.
- Support codes live 600 s, at most 4 per device. A failed redemption counts against
  the source's `RATE_MAX_AUTH_FAILURES` and a relay-wide budget of 60 per minute
  (`429 support_code_throttled`), both checked before the code is looked up.
- `POST /v1/auth/sso/verify` requires a nonce from `POST /v1/auth/sso/nonce` (single
  use, 600 s) that matches the ID token's `nonce` claim.
- Every relay map that can grow is bounded by size and age (sessions and their
  per-session maps, signals, viewer queues, promoted viewers, pending transfers,
  SSO states, tokens and nonces); see the limits below.

Relay request limits (`rust/lumina-relay/src/routes.rs`, `rate_limit.rs`, `state.rs`):

| Constant | Value |
| --- | --- |
| `MAX_REQUEST_BODY_BYTES` | 128 KiB |
| `MAX_IN_FLIGHT_REQUESTS` / `ADMISSION_QUEUE_TIMEOUT` / `REQUEST_TIMEOUT` | 256 / 1 s / 15 s |
| `MAX_BUCKETS` / `GLOBAL_BUDGET` | 65536 / 12000 per 60 s; above `GLOBAL_CONTENDED_AT` (6000) a source (IPv4 /32, IPv6 /64 and its /48) is held to `GLOBAL_FAIR_SHARE` (93), so exhausting the budget needs at least 65 sources |
| `RATE_MAX_DEFAULT` / `RATE_MAX_CONNECT` / `RATE_MAX_SIGNAL` / `RATE_MAX_AUTH_FAILURES` | 60 / 8 / 600 / 30 per 60 s, per IPv4 address or IPv6 /64 (auth failures include failed support-code redemptions) |
| `RATE_MAX_REGISTER` | 10 per 600 s |
| `SUPPORT_CODE_TTL_SEC` / `MAX_LIVE_SUPPORT_CODES_PER_DEVICE` / `GLOBAL_SUPPORT_FAILURE_BUDGET` | 600 s, single use / 4 / 60 failures per 60 s relay-wide |
| `MAX_SESSIONS_PER_DEVICE` / `MAX_OPEN_SESSIONS` | 32 / 65536 |
| `MAX_PENDING_TRANSFERS` / `PENDING_TRANSFER_TTL_SEC` | 1024 / 600 s (or until the handoff's session is evicted) |
| `QUEUED_VIEWER_IDLE_TTL_SEC` / `PROMOTED_PICKUP_TTL_SEC` | 180 s / 120 s |
| SSO `MAX_PENDING_AUTHORIZATIONS` / `MAX_RELAY_TOKENS` / `MAX_PENDING_NONCES` / `NONCE_TTL` | 4096 / 16384 / 4096 / 600 s |
| `WEBRTC_SIGNAL_TTL_SEC` / `MAX_ICE_CANDIDATES` | 600 s / 64 |
| `ONLINE_TIMEOUT_SEC` | 90 s |
| `MAX_QUEUE_SIZE_DEFAULT` | 5 |

Not rate-limited: `/v1/devices/pending`, `/v1/devices/{id}/queue`, transfer
accept/decline, magic link, `/v1/auth/sso/callback`, `/v1/auth/sso/config` and
`/health`.

## 11. File-access policy

All live file handling goes through `FileTransferActor` / `FileTransferSession`
(`rust/lumina-transport/src/file_transfers.rs`), which also takes `MSG_LIST_DIR`. The
policy is `RemoteFilePolicy` in `rust/lumina-core/src/file_browser.rs`, with separate
read and write rules (`RemoteAccess::{Read, Write}`).

Path resolution (`RemoteFilePolicy::resolve`): `..` is rejected before resolving; the
path is canonicalized (relative paths under home) and must lie inside the canonical
home directory.

Denied for both reads and writes (`check`), with case-insensitive matching on macOS
and Windows:

- any path component starting with `.`;
- `library`, `appdata`, `applications`, `startup` at any depth (`DENIED_COMPONENTS`);
- known secret stores such as `.ssh`, `.aws`, `.kube`, browser profiles and `snap`
  (`SECRET_STORES`);
- Lumina state folders and the platform config, data, state and cache folders with
  `lumina` (`LUMINA_STATE`, `lumina_state_roots`);
- `$LUMINA_SHARING_DIR`;
- paths the host registers at startup (`PROTECTED_HOST_PATHS`, filled by
  `private_paths::protect_host_path`).

Denied for writes only (`EXECUTION_LOCATIONS` and `RemoteFilePolicy::check`):
`bin`, `.local/bin`, autostart, systemd, `environment.d`, Hyprland, uwsm and fish
configuration, shell rc files, `.xinitrc`, `.xprofile` and `Library/LaunchAgents`;
`Documents/PowerShell` and `Documents/WindowsPowerShell` at any depth (covering
`OneDrive/Documents`) and under the platform documents folder; `*.desktop` files
placed directly in `~/Desktop` or the platform desktop folder.

Reads:

- Listings skip hidden and denied entries; a visible symlink into a protected
  location is hidden. A listing carries at most `MAX_DIR_ENTRIES` (10,000) entries,
  examines at most `MAX_DIR_SCAN` (100,000) and carries at most `MAX_DIR_LIST_BYTES`
  (3 MiB) of entries. When it stops early it sets the optional `truncated` field,
  which is omitted when false. A missing, denied, protected or outside-home path
  answers `Not found or not available`, and an allowed file answers
  `Not a folder`. OS error text is never returned.
- Downloads walk the resolved path with `openat` and `O_NOFOLLOW` and open the file
  with `O_RDONLY|O_NOFOLLOW|O_NONBLOCK|O_CLOEXEC`. On Windows the leaf is opened with
  `FILE_FLAG_OPEN_REPARSE_POINT` and refused if it is a reparse point. The opened
  handle must be a regular file (`open_regular_download`).

Writes (uploads), `rust/lumina-core/src/file_transfer.rs`:

- Default destination `~/.lumina/incoming/<sanitized transfer id>_<name>`. The host
  creates it `0700` and tightens an existing one it owns, with its `.lumina` parent
  (`set_private_incoming_directory`). A viewer may choose a directory; empty means
  `~/Downloads` (`resolve_upload_directory`). The final file name is checked against
  the write rules.
- `sanitize_file_name` keeps the last path segment (`.` and `..` become
  `received.bin`) and replaces with `_`: control characters; `< > : " / \ | ? *`;
  trailing spaces; bidi controls (U+061C, U+200E/F, U+202A to U+202E, U+2066 to
  U+2069); zero-width and other invisible format characters (U+00AD, U+180E, U+200B
  to U+200D, U+2060 to U+2064, U+206A to U+206F, U+FEFF, U+FFF9 to U+FFFB). Transfer
  ids keep `[A-Za-z0-9._-]`.
- On Unix the destination directory is opened with `O_DIRECTORY|O_NOFOLLOW` on
  every component, and the file is created relative to it with
  `openat(O_CREAT|O_EXCL|O_NOFOLLOW|O_CLOEXEC, 0600)`. Identity checks and
  partial-file removal (`unlinkat`) use that held descriptor. Other platforms use
  `create_new`. An existing file or symlink fails with `DestinationExists`. Single
  files are written in place, without a temporary name. Partial files are removed
  on cancel, failure or session end.
- Budgets (`UploadLimits`, `rust/lumina-core/src/file_transfer/limits.rs`), per
  authenticated connection:
  - A declared size above the per-file limit, or above the connection limit after
    the bytes already accepted and those still owed by active transfers, is
    refused before anything is created.
  - While streaming, every accepted byte counts against both limits, including
    bytes of partial files that were later removed. A chunk past the declared size
    fails.
  - The destination's filesystem must keep the declared size, plus what other
    active transfers still owe, plus a reserve free. The reserve is 5% of the
    filesystem, clamped to 1 to 4 GiB, or `--upload-free-space-reserve`. It is
    checked at start and every 64 MiB (`f_bavail` via `fstatvfs`; not checked on
    Windows).
  - Folder uploads are checked at `SealUpload` and per file.
  - Every refusal reaches the viewer as `write_failed` and removes the partial file.
  - Defaults: 16 GiB per file, 64 GiB per connection (`--max-upload-file-size`,
    `--max-upload-session-size`). Viewers receiving downloads are not limited.
- The embedded (FFI) host registers its certificate, the app credential key files
  beside it and in `~/.lumina`, and `~/.lumina` itself
  (`rust/lumina-ffi/src/host/private_paths.rs`). The private folder cache
  `lumina-folder-receipts` is a Lumina state root.
- Folders (Unix only): manifest version 1, at most 4096 entries, depth 64, 2 MiB
  manifest, 255-byte segments (`FolderManifest::validate`,
  `rust/lumina-core/src/folder_transfer.rs`). Data is staged in a private `0700`
  cache and published with `renameat(RENAME_NOREPLACE)`. The destination parent must
  not be group- or world-writable (and on Apple must not have a write ACL).
- Integrity relies on the authenticated channel, sequential offsets and an exact size
  check. No checksum is sent.

## 12. Limits and admission budgets

| Constant | Value | File |
| --- | --- | --- |
| `MAX_PENDING_HANDSHAKES` / `MAX_HANDSHAKES_PER_SOURCE` | 64 / 8; stateless Retry before any state | `rust/lumina-transport/src/quic.rs` |
| TLS handshake deadline | 5 s | same |
| QUIC idle timeout / keep-alive | 30 s / 2 s | `QuicConfig::default`, `tls::transport_config` |
| Datagram send buffer | 16 KiB | `tls::transport_config` |
| `PRE_AUTH_TOTAL` / `PRE_AUTH_PER_SOURCE` | 32 / 4 (also covers ask-to-connect) | `rust/lumina-host-agent/src/direct_viewers.rs` |
| Authenticated viewer slots | `--max-viewers`, default 5 (`DEFAULT_MAX_VIEWERS`) | `rust/lumina-host-agent/src/relay_host.rs`, `cli.rs` |
| Handshake credential candidates | 256 | `server_handshake_inner`, `rust/lumina-transport/src/handshake.rs` |
| `HANDSHAKE_TIMEOUT` | 10 s | same |
| `TRUST_CHECK_INTERVAL` | 1 s | `rust/lumina-host-agent/src/direct_session.rs` |
| `TRUST_FRESHNESS_GRACE` | 5 s | `rust/lumina-host-agent/src/trust_store.rs` |
| Ask-to-connect `MAX_PENDING` / `MAX_PER_MINUTE` / per source / per name | 3 / 12 / 3 / 3 | `rust/lumina-host-agent/src/access_request.rs` |
| `DECLINED_COOL_DOWN` / `ANSWER_WINDOW` | 30 s / 60 s | same |
| `REMEMBERED_COMMITMENTS` / `COMMITMENT_MEMORY` | 256 / 10 min | same |
| `EXCHANGE_WAIT` | 10 s | `rust/lumina-transport/src/access.rs` |
| `ACCESS_EXCHANGE_MAX_BYTES` | 1024 | `rust/lumina-core/src/control.rs` |
| `MAX_PRE_AUTH_PAYLOAD_BYTES` (any frame before authentication) | 16 KiB | same |
| `SESSION_TRANSFER_MAX_BYTES` | 8 KiB | same |
| `MAX_CONTROL_PAYLOAD_BYTES` | 4 MiB | same |
| `MAX_VIDEO_PAYLOAD_BYTES` | 8 MiB | `rust/lumina-core/src/protocol.rs` |
| `SESSION_INTENT_MAX_BYTES` | 8 KiB | `rust/lumina-core/src/control.rs` |
| `ClipboardPayload::MAX_IMAGE_BYTES` | 2.5 MiB | same |
| `FILE_CHUNK_SIZE` | 64 KiB (32 KiB on WebRTC) | same; `file_transfers.rs` |
| `MAX_TRANSFER_ID_BYTES` / `MAX_FILE_NAME_BYTES` / `MAX_FILE_PATH_BYTES` | 256 / 4096 / 4096 | `rust/lumina-core/src/control.rs` |
| `MAX_ACTIVE_FILE_TRANSFERS` (inbound) | 8 | `rust/lumina-core/src/file_transfer/receiver.rs` |
| Outbound downloads | 8; 30 s inactivity | `rust/lumina-transport/src/file_transfers.rs` |
| `MAX_FOLDER_ENTRIES` / depth / manifest | 4096 / 64 / 2 MiB | `rust/lumina-core/src/folder_transfer.rs` |
| Concurrent folder scans | 2, process-wide (`EnumerationSlot`) | same |
| Upload size per file / per connection | 16 GiB / 64 GiB, `--max-upload-file-size` / `--max-upload-session-size` (`DEFAULT_MAX_UPLOAD_FILE_BYTES`, `DEFAULT_MAX_UPLOAD_SESSION_BYTES`) | `rust/lumina-core/src/file_transfer/limits.rs`, `rust/lumina-host-agent/src/cli.rs` |
| Upload free-space reserve / recheck | 5% of the disk, clamped to 1 to 4 GiB (`--upload-free-space-reserve`) / every 64 MiB (`FREE_SPACE_RECHECK_BYTES`) | `rust/lumina-core/src/file_transfer/limits.rs` |
| `MAX_DIR_ENTRIES` / `MAX_DIR_SCAN` / `MAX_DIR_LIST_BYTES` | 10,000 / 100,000 / 3 MiB | `rust/lumina-core/src/file_browser.rs` |
| `CONTROL_WRITE_TIMEOUT` / `AUDIO_WRITE_TIMEOUT` / `VIDEO_WRITE_TIMEOUT` | 3 s / 3 s / 10 s | `rust/lumina-transport/src/quic.rs` |
| WebRTC `CONTROL_WRITE_TIMEOUT` | 3 s | `rust/lumina-transport/src/webrtc.rs` |
| Tunnel header / dial / open per connection (`TunnelLimits`) | 5 s / 10 s / 16 | `rust/lumina-transport/src/quic.rs` |
| `DEMOTED_QUEUE_CAPACITY` | 32 | same |
| `MAX_SCTP_MESSAGE_SIZE` | 64 KiB | `rust/lumina-transport/src/webrtc.rs` |
| Datagram reassembly | 4 frames, 16 MiB, 35 ms / 120 ms | `rust/lumina-transport/src/frame_datagrams.rs` |
| `MAX_TEXT_BYTES` (input text) | 16 KiB | `rust/lumina-host-agent/src/input_injection.rs` |
| `COMPANION_MAX_REQUEST_BYTES` | 4096 | `rust/lumina-core/src/companion.rs` |
| `MAX_REPLAY_ENTRIES` / `REPLAY_TTL_MILLIS` | 32 / 30 s | `rust/lumina-host-agent/src/companion_replay.rs` |
| `MAX_PENDING_RESPONSE_BYTES` / `MAX_PENDING_SESSIONS` / `MAX_CONNECTING_SESSIONS` | 256 KiB / 128 (longer lists truncated) / 8 | `rust/lumina-host-agent/src/relay_host.rs` |
| `PRE_AUTH_TIMEOUT` (relay host) | 45 s | same |
| Embedded invitation lifetime | 1..3600 s | `rust/lumina-ffi/src/host/grants.rs` |
| Embedded `MAX_CONCURRENT_SETUPS` / `REPLACEMENT_LIVENESS_WINDOW` | 4 / 4 s | `rust/lumina-ffi/src/host/listener.rs` |
| Browser invitation lifetime | at most 300 s | `app/web/src/host.js` |

Relay server limits are in [section 10](#10-relay). There is no rate limit on
authenticated control messages, input or keyframe requests.

## 13. Threat model

### Defended

| Adversary | Defence |
| --- | --- |
| Passive network observer | TLS 1.3 (direct) or DTLS (relay), plus inner ChaCha20-Poly1305 with ephemeral post-quantum hybrid `X25519 + ML-KEM-768` keys |
| Active LAN attacker on a paired direct connection | TLS pin on the host certificate, then the credential-bound mutual proof |
| Unpaired device on the LAN | Pairing is required off loopback. Ask-to-connect is opt-in and rate-limited, and needs a person to compare a six-digit commit-then-reveal code (10^-6 per attempt) |
| Relay operator or relay compromise | Never receives the endpoint credential. Without it, it cannot complete the inner handshake or read or forge control and video records. Even with a leaked credential it cannot impersonate a pinned host: bound handshakes bind both DTLS fingerprints and require the host's signature with its pinned certificate key. Signaling roles are enforced per token |
| Revoked or rotated device | Rejected at admission; live sessions close within the check interval (1 s) |
| Replay or reordering of records | Strict monotonic counter on every channel except MoQ |
| Header tampering on video | 25-byte header is AEAD associated data |
| Pre-authentication resource use | Stateless Retry, per-source handshake and pre-auth budgets, payload caps |
| Remote file access to secrets | Home-only resolution, deny lists, the host's registered private paths (dedicated and embedded hosts), creation under a held directory descriptor |
| Filling the host's disk | Per-file and per-connection upload budgets enforced on streamed bytes, free-space reserve |
| Replacing the trust store with an older or unsealed copy | Revision anchor kept with the wrapping key; pre-v3 formats refused once anchored |
| Pivoting through tunnels | Loopback-only targets unless `--tunnel-allow`, checked after resolution; header deadline and per-connection cap |

### Non-goals

- **Compromised host OS or same-user processes.** A same-user process can read the
  trust-store key (file fallback) or ask the keyring for it, and can write
  ask-to-connect answer files. Credentials are stored for comparison, not hashed.
- **A malicious host against its viewer.** The host can show anything, read uploads,
  and log what the viewer sends.
- **Relay availability and metadata.** The relay can deny service, delay traffic, and
  see addresses, timing, sizes, device ids and session lifetimes.
- **Traffic analysis.** No padding; frame sizes and timing reveal screen activity and
  typing.
- **Denial of service by an authenticated peer.** Input, keyframe requests and
  listings are not throttled. Disk use is bounded by the upload budgets
  ([section 11](#11-file-access-policy)).
- **Low-entropy credentials.** The handshake is not a PAKE. A relay that sits in the
  middle of DTLS sees a client proof and could test credential guesses offline.
  Generated credentials have at least 128 bits of entropy; this matters only for
  user-chosen or legacy secrets.
- **First contact.** Ask to connect delivers the new credential under the TLS session
  the person verified with the six-digit code. Each attempt by a man in the middle
  matches with probability 10^-6, bounded by the admission rate limits
  ([section 4](#4-ask-to-connect-unpaired-access-request)); there is no stronger
  out-of-band channel.
- **Same-user rollback.** The trust store's revision anchor lives in the key store;
  a process that can write both the store and the key store can roll it back.
- **MoQ.** Development only: no forward secrecy, a password-only key, no replay
  protection, and plaintext when the credential is empty.
- **Web viewer code origin.** The page that runs the browser viewer sees keys and
  pixels; its origin must be trusted (see [SECURITY.md](SECURITY.md)).

## 14. What an external reviewer should focus on

1. **Ask-to-connect.** `rust/lumina-crypto/src/access_sas.rs` (commitment, code,
   reflection checks), `rust/lumina-transport/src/access.rs` (message order, size
   caps, no fallback), `rust/lumina-host-agent/src/access_request.rs` (admission,
   commitment memory, grants). The credential is still delivered under first-contact
   TLS only, and the comparison is done by a person.
2. **The key schedule and transcript.** `rust/lumina-crypto/src/keys.rs`
   (`SessionSecret::derive_hybrid`, `key`), `pq.rs` (ML-KEM-768 FIPS 203),
   `handshake.rs` (`transcript_for`). Hybrid combiner (domain-separated
   `X25519 || ML-KEM-768` shared secrets as HKDF salt, credential as IKM;
   `SHA-256(transcript)` in HKDF-Expand and HMAC proofs). Channel binding and host
   signature: `rust/lumina-transport/src/handshake.rs`, `host_identity.rs`,
   `dtls_channel_binding` in `webrtc/mod.rs`; strict `bound: true` enforcement for
   pinned viewers.
3. **Multi-credential verification.** `server_handshake_inner` in
   `rust/lumina-transport/src/handshake.rs`, with `authenticate_direct_control` in
   `rust/lumina-host-agent/src/direct_session.rs`.
4. **The record layer and nonce ownership.** `rust/lumina-crypto/src/cipher.rs`;
   `split_sender` and `write_control_record` in `rust/lumina-transport/src/quic.rs`;
   `Encryptor` lifetimes in `stream_to_client` and `host/listener.rs`.
5. **Relay sessions.** The pinned relay handshake in `webrtc_connect_viewer_for`
   (`rust/lumina-ffi/src/webrtc_transport.rs`) and its host side in
   `rust/lumina-host-agent/src/relay_host.rs`; the unbound path that browser peers
   use (`app/web/src/native-handshake.js`, `app/web/src/ml-kem-768.js`); relay
   signaling roles in `rust/lumina-relay/src/routes/`.
6. **Trust store.** `trust_store.rs` and `trust_key.rs`: v3 header as AAD, key
   source selection and fallback, migration from v2 and plaintext, recovery
   promotion, live freshness policy.
7. **File access.** `rust/lumina-core/src/file_browser.rs` (`RemoteFilePolicy`, deny
   lists, listing errors), `file_transfer.rs` (create by path after
   canonicalization), `rust/lumina-core/src/folder_transfer.rs`.
8. **Admin surfaces.** Tunnels (`run_tunnel_acceptor`, `tunnel_policy.rs`, TLS-only),
   power actions and VPN (`rust/lumina-host-agent/src/control.rs`).
9. **Control phases.** `ControlPhase` in `rust/lumina-core/src/control.rs` and where
   the transports apply it (`quic/control.rs`, `webrtc/mod.rs`).

## Known gaps and open questions

### Protocol and code

1. **Browser peers run the unbound handshake.** The browser viewer and browser
   host (`app/web/src/native-handshake.js`) run the post-quantum hybrid version 1
   handshake without `bound: true`, and browser-screen pairings carry no host
   identity. Those sessions have no outer channel binding, and on relay WebRTC
   they authenticate the host by the credential alone, so a holder of the
   credential can impersonate the host to that viewer.
2. **Owner invitations are bearer credentials.** An invitation gives its single
   viewer place to any holder while the owner's viewer is not connected
   ([section 3.3](#33-embedded-owner-invitation)).
4. **File system.** Windows downloads check only the final path component for
   reparse points, and Windows has no free-space check (the upload budgets still
   apply). Folder entry names may contain bidi controls: `valid_component`
   (`folder_transfer.rs`) rejects instead of sanitizing and also gates host folder
   downloads. A truncated listing is a directory-order subset, not the first
   entries by name.
5. **Relay server.**
    - Raw OIDC ID tokens accepted at `/v1/devices/register` and as the connect-time
      SSO fallback are not nonce-bound (signature, `iss`, `aud`, `exp` only); only
      `/verify` binds a relay nonce.
    - Under contention (global usage above 6000 per minute), heavy legitimate
      sources such as 5 Hz web signaling pollers are held to 93 requests per minute.
    - Support codes remain 6 digits; guessing is bounded at 60 failures per minute
      relay-wide (expected hits at most 60·L/10^6 per minute for L live codes).
    - Support-code redemption consumes the code when the relay commits the
      session. Retry with the same unexpired code after an offline, capacity,
      or storage failure. If a lost response leaves the code already redeemed,
      request a new code.
    - Password rotation through `/v1/devices/connect` still opens a session.
6. **MoQ in development** publishes unencrypted video under the empty anonymous
   development credential ([section 7.6](#76-moq)).
7. **Authenticated peers are not rate-limited.** Input, keyframe requests, session
   transfer audit records and listings are bounded per message but not throttled.

### Documentation and comments that disagree with the code

None known. The comments and documents that disagreed when this document was
first written (the handshake framing and `password_video_key` comments in
`rust/lumina-crypto`, the client vault prefix in `keys.rs`, the audio-key and
relay-pinning statements in [PAIRED_RELAY_PROTOCOL.md](PAIRED_RELAY_PROTOCOL.md),
the relay's `sessionSecret` and transfer comments, and the session transfer
audit record, which now stores only whether a note was attached) were corrected
in the same change. Report new disagreements against this document.
