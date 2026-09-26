# Security

Lumina encrypts session media between viewer and host: media keys are derived
on the endpoints and the relay stores none of them. That is a statement about
*storage*, not blind trust — the relay verifies the device password server-side
and therefore *observes* it at connect time. The exact boundary is spelled out
in [Relay trust model](#relay-trust-model); read it before relying on any E2EE
claim below. Full protocol detail lives in
[ARCHITECTURE.md §4](../ARCHITECTURE.md).

## End-to-end encryption

Session keys are established over the control stream by an authenticated ephemeral **X25519 ECDHE** handshake (length-prefixed JSON frames before normal traffic):

```
viewer                                               host
ClientHello{eph_pub, random}           ─────►
                                       ◄─────        ServerHello{eph_pub, random}
AuthProof{client→proof}                ─────►        (host verifies; aborts on mismatch)
                                       ◄─────        AuthProof{server→proof}
```

Both sides derive a `SessionSecret` via **HKDF-SHA256** over the ECDHE shared secret, a shared credential (device password / access code — see the [trust model](#relay-trust-model) for who can see it), and the full transcript (binds public keys + randoms → blocks downgrade/reflection). Per-stream **ChaCha20-Poly1305** subkeys are derived with distinct labels (`ctrl-c2s/s2c`, `video-s2c`, `audio-c2s/s2c`, `auth`), so each AEAD channel has an independent monotonic nonce counter.

**Properties:** forward secrecy (ephemeral keys) against anyone who never knew
the session credential, and third-party resistance — an observer without the
credential cannot derive the keys even when relaying the entire handshake. This
does **not** make the relay untrusted-proof: see the trust model below. The
relay/WebRTC path uses a credential-derived `password_video_key` (no forward
secrecy) only when no data-channel ECDHE is run.

### Web viewer

- **Supported browser path:** password-derived video key (`password_video_key` /
  HKDF-SHA256). The relay stores only a scrypt hash of the password, but it
  *observes* the plaintext at connect time (see
  [Relay trust model](#relay-trust-model)) — a relay that captured it can
  decrypt this path's media. **No forward secrecy** when the browser decrypts
  itself.
- **Native FS via local gateway (recommended LAN web):** run
  `lumina-web-gateway --device-password <secret>` (or `LUMINA_DEVICE_PASSWORD`).
  The gateway completes the **same X25519 `client_handshake`** as native viewers,
  then decrypts video before WebSocket delivery (`e2ee_mode: gateway-native-fs`).
  Host↔gateway is forward-secret; the browser receives plaintext frames over the
  local WS hop (gateway is a trusted local bridge, not a public relay).
- **Web WAN/relay FS:** browser X25519 over the WebRTC control data channel
  (`webrtc-native-fs`) when the host completes `server_handshake_webrtc`.
  Wormhole/support sessions use a relay-minted per-session `sessionSecret`
  (not the device password). Password-derived video remains the fallback when FS
  handshake is unavailable.


**Empty device password is not E2EE.** `password_video_key(&[])` is publicly
derivable. The web gateway only advertises `"e2ee": true` when
`--device-password` / `LUMINA_DEVICE_PASSWORD` is non-empty (native FS path).
Operators must set a device password for confidential sessions.

## Local security-input gate

The deterministic parser, media-authentication, lease-authorization, input
cleanup, and stale-session checks can be run without a relay or device:

```sh
./scripts/test-security-inputs.sh
```

This is a local regression gate. It is not fuzzing, interoperability,
cross-network, CI, or production security evidence.



## Support codes (wormhole) and 2FA

One-time support codes (`POST /v1/devices/support-code` / `support-connect`) are
**owner-token gated at mint** and **single-use**. They intentionally do **not**
require a second TOTP factor on redeem: the code itself is the short-lived second
factor (and expires). Device-password connect (`/v1/devices/connect`) still
enforces TOTP when enabled.

Wormhole sessions receive a relay-minted `sessionSecret` so helpers never learn
the device password. **The relay knows this secret** (it also issues
`hostCertB64`), so support/wormhole encryption holds only against passive
observers and other relay clients — not against the relay operator, who can
MITM the ECDHE handshake. Hosts without a device password refuse empty
`password_video_key` when ECDHE is unavailable.

## Credential storage

- `CredentialVault` persists per-host VNC/RDP/relay passwords in a SQLDelight
  `host_credential` table, sealed with `SecretCipher`.
- `SecretCipher` prefers a Rust ChaCha20-Poly1305 backend registered by the
  engine. JVM keeps an AES-GCM implementation for isolated domain operation;
  iOS uses only the engine backend so key custody remains in Keychain.
- **Desktop key custody:** a random 32-byte key is stored at
  `~/.lumina/credential.key` (POSIX mode `0600` when supported). Offline
  theft of the DB alone is not enough; the key file is also required.
- **Android key custody:** a random 32-byte data key is encrypted by a
  non-exportable AES-GCM key in Android Keystore; only the wrapped blob is stored
  in app-private files.
- **iOS key custody:** a random 32-byte key is stored in the iOS Keychain
  (`kSecClassGenericPassword`, this-device-only).
- Config credential fields are sealed at the storage boundary; config files are
  `chmod 0600` on POSIX. Unsealed or invalid values are rejected and must be
  entered again.
- **Rename compatibility:** the at-rest seal is keyed by the random device key
  (never by a product-labeled KDF), so pre-rename blobs stay readable. Desktop
  installs from before the LuminaFlex → Lumina rename are migrated once at
  startup (`~/.luminaflex` → `~/.lumina`, moving config, vault DB, and the key
  file together — `LegacyConfigDirMigration`); Android/iOS paths are
  app-scoped and were never renamed.

## Relay trust model

The relay is **partially trusted**. Three properties are often conflated; the
code draws these boundaries:

**(a) Relay authorization — the relay sees the device password.**
`POST /v1/devices/connect` (`connect_device` in
`rust/lumina-relay/src/routes/device_routes.rs`) receives the plaintext device
password over TLS and verifies it server-side against the stored scrypt hash
(plus TOTP when enabled). The relay therefore *observes* the password on every
connect; only its at-rest storage is hash-only. Because the same password is
the E2EE credential for device-password relay sessions (it is mixed into the
HKDF handshake), a relay operator who captured it can derive password video
keys and satisfy both ECDHE `AuthProof`s — i.e. impersonate either endpoint.
Mitigation: connect accepts `?rotate_password=true` (surfaced in the app as
device password rotation), which invalidates the just-observed password
immediately. Rotation bounds the lifetime of what the relay saw; it cannot
hide each newly issued password from the relay, and TOTP gates connect
without cryptographically binding the session to that viewer.

**(b) Endpoint authentication — native sessions.** Native viewer↔host sessions
run the transcript-bound X25519 ECDHE handshake end-to-end
(`rust/lumina-crypto/src/keys.rs`); the relay brokers signaling and relays
bytes but cannot passively decrypt or actively MITM native session media
*without* the session credential. Anyone without the credential — other relay
clients, passive observers, a relaying MITM — cannot derive session keys;
ephemeral keys give forward secrecy against observers who never saw the
credential. This is protection against third parties, not against the relay
operator in (a).

**(c) Documented exception — browser password-derived video.** The in-browser
viewer that decrypts itself (Web viewer above) uses `password_video_key`:
relay-transited, **no forward secrecy**, and decryptable by anyone holding the
device password — including a relay that captured it at connect.
Wormhole/support sessions instead use a relay-minted `sessionSecret` the relay
knows by design, so they hold only against passive observers and other relay
clients.

## Relay security

- HTTP signaling over **axum + rustls TLS** (`:8080`); device registry backed by
  **rusqlite**.
- On register, issues a **9-digit device ID** + one-time password; stores only a
  **scrypt hash** — never plaintext. Plaintext / `plain$` password rows are
  rejected at verify time.
- Session minting requires device credentials: `POST /v1/devices/connect` (or the
  password-gated deprecated `POST /v1/sessions`). `GET /v1/sessions/{id}` returns
  **metadata only** and requires proof of possession — it never returns the
  bearer token to anonymous callers.
- Brokers WebRTC SDP/ICE, serves STUN/TURN bootstrap, and rate-limits requests.
- Cannot passively decrypt native ECDHE session media (see (b) above — the
  credential caveat in (a) still applies).
- Tokens are scoped: a device bearer token vs. a session token; automation
  endpoints are auth-gated.

## Responsible disclosure

Found a vulnerability? **Do not open a public issue.** Use GitHub's **Report a vulnerability** (Security → Advisories) on [bernaferrari/luminaflex](https://github.com/bernaferrari/luminaflex/security/advisories/new) with a description and repro. We acknowledge within 72 hours and target a fix + advisory within 90 days, crediting reporters in the advisory.

Security-relevant code: `rust/lumina-crypto`, `rust/lumina-relay`, `:shared:domain` (`CredentialVault`, `SecretCipher`).
