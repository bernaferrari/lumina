# Paired relay protocol, version 1

## Authority

The relay arranges SDP/ICE and transports bytes. It does not mint endpoint authority. Endpoint credentials come from either a locally confirmed, non-legacy device pairing or a grant created by the running capture owner. Relay passwords, support codes, tokens, `sessionSecret` and relay-provided certificates are never sources of the endpoint proof.

Native dedicated hosts use their local device trust store, retain the matched grant and enforce its current scopes. Embedded hosts use a private owner grant ID resolved against native capture state; their host authorization envelope contains only `{luminaHostAuth:2,sessionToken,grantId}`. Caller-supplied credentials or scopes cannot create that grant. Viewer native sessions and capture authority have independent lifetimes.

## Handshake and readiness

Peers exchange version 1 `ClientHello` and `ServerHello` records carrying ephemeral 32-byte X25519 public keys, 32-byte random nonces, and FIPS 203 ML-KEM-768 encapsulation key (1,184 bytes) / ciphertext (1,088 bytes), plus an optional `bound: true` flag for channel and certificate binding. HKDF-SHA256 extracts with the domain-separated hybrid combiner (`"lumina-v1/hybrid-x25519-mlkem768\0" || x25519_ss || mlkem768_ss`) as salt and the private credential as input, then expands each key with its label and `SHA-256(transcript)`. Mutual HMAC proofs bind `SHA-256(transcript)` and the credential. The server verifies the client proof before exposing capture or control; the viewer verifies the server proof before reporting readiness.

The final proof uses the handshake framing. Directional control AEAD is installed only after final proof verification/sending completes, so no peer encrypts a proof while its counterpart is still parsing plaintext handshake messages. Both hello versions must equal `1` and `bound` flags must match; malformed key, random, or KEM lengths fail authentication.

## Records

Control AEAD keys use the HKDF labels `lumina-v1/ctrl/c2s` and `lumina-v1/ctrl/s2c`. Video uses `lumina-v1/video/s2c` (`rust/lumina-crypto/src/keys.rs`). Audio travels as `MSG_AUDIO_FRAME` control records under the control keys; the `lumina-v1/audio/*` labels are defined but no production path derives them. The wire record is `nonce[12] || ciphertext || Poly1305 tag[16]`; nonce bytes 0–3 are zero and bytes 4–11 are a little-endian u64 sequence. Each directional key owns its counter. A failed authentication must not advance the receiver counter.

Video associated data is exactly the encoded header:

| Offset | Length | Value |
| --- | --- | --- |
| 0 | 4 | `LMN1` |
| 4 | 1 | Keyframe bit 0, encrypted bit 1; all other bits invalid |
| 5 | 8 | Timestamp in microseconds, unsigned little-endian |
| 13 | 4 | Width, unsigned little-endian |
| 17 | 4 | Height, unsigned little-endian |
| 21 | 4 | Full wire payload length, unsigned little-endian |

The encryption bit is set before sealing. The payload length includes the nonce, tag and any MoQ salt prefix. Packet decoding requires an exact header/payload length; plaintext and empty/tag-only authenticated video never reach the paired decoder. A timestamp, dimension or flag mutation fails AEAD authentication without consuming the valid record. This metadata is also validated before it becomes timing/decoder state.

## Scope and retirement

View authorizes screen/audio and display settings. Input, clipboard and file transfer are separately granted. The input JSON lane accepts only supported input kinds; it cannot carry a clipboard mutation. Text clipboard work uses its separately scoped message and retains the exact owner grant and transport through the bounded callback queue. Unrecognized scopes/actions fail closed. Each accepted embedded session retains the exact immutable owner grant snapshot and observes its expiry/revocation signal. Dedicated host sessions revalidate local device trust. Receive admission checks closure before and after waiting, so queued commands do not bypass retirement.

A new owner invitation rotates the private credential and grant ID. The exported invitation slot stays stable (`owner-invitation`) so an explicitly confirmed replacement does not accumulate ambiguous active viewer credentials. A relay routing ID is a separate optional route. On relay sessions a native viewer authenticates the host by its pinned certificate as on direct QUIC: the bound handshake (`bound: true`) binds both DTLS fingerprints as signalled and the host signs the transcript with its certificate's key (`webrtc_connect_viewer_for` in `rust/lumina-ffi/src/webrtc_transport.rs`; see [PROTOCOL.md](PROTOCOL.md) section 5). A relay that rewrites a fingerprint, or a holder of the pairing credential without the host key, cannot complete it. Browser peers and browser-screen pairings have no pin and run the unbound version 1 `X25519 + ML-KEM-768` handshake (`bound: false`).

## Relay endpoint rules

These rules bound what a relay credential can do. None of them is endpoint authentication; the handshake above still decides who the peers are.

- **Two session tokens.** Every relay session has a viewer token, returned to whoever opened the session (`/v1/devices/connect`, `/v1/devices/support-connect`, `/v1/api/sessions/create`, a queue promotion or an accepted handoff), and a host token, returned only by the device-authenticated `GET /v1/devices/pending` as `sessionToken`. Hosts use the token the pending poll gave them, so existing hosts need no change. Ledger rows written before host tokens existed get one minted on first use or rehydration.
- **Signaling roles.** `POST /v1/webrtc/signal` takes the side from the token. Only the viewer token may write `offer`, only the host token `answer` (otherwise `403 signal_role_forbidden`). ICE entries are stamped `role: "viewer"` or `role: "host"` from the token; a `peerRole` that disagrees is a 403. Offer and answer are write-once: an identical re-post is accepted, a different SDP is `409 signal_already_set`. There is no renegotiation path. Any other `role` is `400 signal_role_unknown`. Both tokens may read the room, fetch ICE servers and close the session. Only the viewer token may hand the session off (`403 transfer_role_forbidden`).
- **Session caps.** A device has at most 32 open sessions (`MAX_SESSIONS_PER_DEVICE`, `429 device_session_cap`), well below the host agent's 128-row pending budget, and the relay at most 65536 (`MAX_OPEN_SESSIONS`, `503 relay_session_capacity`). The host agent serves the first 128 rows of a longer list and logs the overflow once.
- **Handoffs.** A session has at most one pending handoff, and a session minted by a handoff cannot be handed on before its target accepts it (`409 transfer_pending`, also checked against the durable ledger). At most 1024 handoffs are in flight (`503 transfer_capacity`). A handoff expires after 600 s or when its minted session is evicted; accepting it then is `410 transfer_expired`.
- **Password rotation.** `?rotate_password=true` on `/v1/devices/connect` also requires `Authorization: Bearer <device token>`. Without it the relay answers `403 rotation_requires_owner` before opening a session.
- **Support codes.** A code lives 600 s and is redeemed once. A device keeps at most four live codes; minting a fifth revokes the oldest. A failed redemption counts against the source's failed-authentication budget, and all sources share 60 failed redemptions per minute (`429 support_code_throttled`). Both budgets are checked before the code is looked up, so a correct guess made after they are spent is refused and does not consume the code.
- **SSO nonce.** `POST /v1/auth/sso/verify` requires `nonce`, obtained from `POST /v1/auth/sso/nonce` (single use, 600 s, at most 4096 outstanding) and sent to the IdP in the authorization request. The ID token's `nonce` claim must equal it. Missing nonce: `400 sso_nonce_required`; unknown, used or expired: `401 sso_nonce_invalid`.

## Evidence

Production Rust/browser handshake drivers interoperate in both host/viewer directions through the explicit Node process fixture. The fixture verifies directional control keys and canonical header AAD in both video directions. Actual browser WebRTC, TURN routing, platform input injection and screen capture still require separate live acceptance; process-pipe tests do not substitute for those gates.
