# Security

## Endpoint identity and relay routing

A paired Lumina connection has two separate credentials:

- **Routing authorization:** the relay device password, support code and session token let the relay arrange a connection. The relay knows these values.
- **Endpoint authorization:** a random private credential from the host's local pairing store or an invitation created by the capture owner. It is not sent to registration, session minting or signaling.

Native paired relay connections require a confirmed local pairing, its pinned certificate identity and WebRTC. A relay-provided certificate or `sessionSecret` cannot replace the local pairing. A connection code alone does not authorize screen, input, clipboard or file access. Local host grants enforce their own scopes and revocation.

The application’s dedicated direct listener starts with `--require-pairing`: an empty trust store admits no client, including on loopback. Exporting a profile requires an explicit device identity and generates a fresh endpoint credential. Retained `legacy` records and credentials copied from those records do not authenticate direct or relay sessions, even after the old record is revoked. They remain available to inspect, revoke or delete. The bare, unconfigured CLI permits anonymous development only on a loopback bind.

Relay exports may include a validated routing device code and relay address. `--relay-routing-password-file` reads a bounded private routing credential into those routing fields; neither it nor relay registration supplies an endpoint handshake candidate or media key.

The relay can observe endpoint addresses, timing, packet sizes and connection metadata. It can deny service or delay traffic. Endpoint authentication and authenticated records protect paired session contents and mutations from an operator that controls routing but does not possess the private pairing credential.

## Authenticated session protocol

Protocol version 2 runs a mutual X25519 handshake on the control channel before normal traffic. Both peers prove possession of the private credential. HKDF-SHA256 binds the ephemeral shared secret, credential and complete handshake transcript. Separate labels derive client-to-server and server-to-client control keys and the server-to-client video key.

Control records use ChaCha20-Poly1305 with independent, monotonic nonce counters. Receive admission rejects plaintext, forged records and replay after authentication. Closing a WebRTC connection rejects queued control records as well as future records.

Video records authenticate the complete 25-byte wire header as associated data: magic, flags, timestamp, dimensions and payload length. The receiver rejects stripped encryption flags and modified headers before decoder admission. Native paired WebRTC/QUIC and browser viewers enforce receive ordering; MoQ's unordered admission is described below.

Version 1 peers need an update. Authenticated paired sessions never fall back to empty credentials, relay credentials or password-derived WebRTC video. For wire details, see [Paired relay protocol](PAIRED_RELAY_PROTOCOL.md). The primitives follow [RFC 8439](https://www.rfc-editor.org/rfc/rfc8439).

After authentication, both QUIC and WebRTC exchange the same bounded, encrypted session intent. The running host reports its selected encoder codec and accepted resolution, frame rate and bitrate before viewer readiness. A provisional decoder choice or an unacknowledged stream profile cannot authorize capture. Peers without this exchange receive an update explanation.

## Invitations and local sharing

The embedded native host keeps authority in the running capture owner, separate from viewer sessions. Copying an invitation creates a random private credential, selected permissions and a monotonic expiry deadline. Creating another invitation revokes the old grant. Expiry, explicit revocation and stopping capture close accepted connections. The invitation's epoch timestamp helps the receiving UI explain expiry; the host's monotonic deadline is authoritative.

A browser host creates its private credential only when the owner requests an invitation. The credential is carried in the URL fragment and stripped before requests, never in the support-code API or signaling. Invitations expire locally after at most five minutes, even without incoming traffic. A fresh invitation rotates the credential and retires the previous connection. Browser screen sharing is view only.

Send invitations privately. Anyone holding one can exercise its permissions during its lifetime. A support code's relay expiry does not extend the owner's grant.

## Ask to connect (first contact)

`--ask-to-connect` lets a device that has no pairing ask the person at the host. It is off by default. The device has no certificate pin yet, so it accepts the certificate it is shown. The owner then compares a six-digit security code on both screens.

The code comes from a commit-then-reveal exchange, as in ZRTP or Bluetooth numeric comparison. The device sends a SHA-256 commitment to a random 32-byte nonce. The host replies with its own nonce. Only then does the device reveal its nonce. The host checks the commitment in constant time, and both sides hash a domain label with the following inputs: the TLS exporter value of the connection as each side sees it, the SHA-256 of the host certificate as each side sees it, the device name as sent, the commitment and both nonces. The code is the first eight bytes of that hash, taken modulo 10⁶. An attacker in the middle runs two TLS sessions, and each one's code depends on a nonce the attacker had to fix before seeing the honest side's nonce. Each attempt therefore has a one-in-a-million chance and cannot be computed in advance. A failed attempt shows mismatching codes to the owner. Shared vectors live in `shared/test-vectors/access-sas.json`.

The exchange is versioned (`MSG_ACCESS_ASK`, version 1). A host refuses a legacy request or a different version with an explanation to update Lumina. A device never falls back to the legacy request. An older host does not recognize the new message and never puts a question on screen. Messages are size-bounded. Each connection runs the exchange at most once, and the host rejects a reused commitment.

Every approval prompt defaults to **Decline**: the Omarchy panel's cursor, the macOS list's preselected item and its Cancel button, and a notification with no default action. The owner chooses **View only**, **Full control** (view, keyboard and mouse, clipboard), or **Full control + files**. Approval never grants app launch, theme, system controls, administration or tunnels. Those require a pairing link or settings.

Up to three questions can wait at once. Each source address (an IPv6 /64 counts as one source) and each claimed device name holds at most one question. Each has a limit of three requests per minute, and the host as a whole accepts at most twelve requests per minute. A declined source waits 30 seconds before it can ask again. A device names itself, so prompts show that name in quotation marks as unverified, together with its address.

## Web viewer code trust

The page's JavaScript can read the invitation fragment, decrypted pixels and session keys. **The viewer application's code origin must be trusted independently of the relay operator.** Loading the viewer from a malicious relay's website cannot protect secrets from that website, even when signaling and media use authenticated encryption.

A trusted installation of the web viewer can select a separate HTTPS relay in Advanced settings, or use the public relay URL included in an owner invitation. The relay must configure `RELAY_ALLOWED_ORIGINS` to allow that trusted application origin. The CSP permits HTTPS connections needed for this arrangement. This separates the trusted application server from the routing service; it does not authenticate downloaded JavaScript by itself.

The local web gateway is a different trust boundary: it authenticates the native host and decrypts media before WebSocket delivery. The gateway and browser hop must be trusted. Do not expose a plaintext gateway WebSocket publicly or describe that hop as endpoint-to-browser encryption.

The gateway requires a private `--pairing-file` exported for a non-legacy device. It uses that file's certificate pin, address and endpoint credential together. It rejects missing screen scope, invalid profiles, oversized files, symlinks and publicly readable files on POSIX systems. The desktop quick-share bundle enrolls this grant once and reuses the persistent host identity and private profile; it does not print a password or carry an endpoint credential in process arguments or environment variables.

## MoQ scope

The MoQ publishing path uses salted credential-derived video keys and authenticates packet headers. It does not implement the per-device mutual proof and directional encrypted control channel used by paired WebRTC. The paired native relay journey therefore requires WebRTC and gives a settings/update explanation for unsupported transport choices. MoQ unordered packet admission allows legitimate reordering and does not provide the strict monotonic replay policy of paired WebRTC/QUIC.

The dedicated host rejects shared `--moq-relay` publication whenever pairing is required or its trust store is configured. Shared publication is restricted to explicit anonymous loopback development; it cannot use a legacy or routing credential. This limitation is separate from the owned, already authenticated per-viewer MoQ bridge.

Do not use a relay-known routing password as a confidential MoQ key or interpret successful relay registration as endpoint authentication.

## Local safety and resource limits

Relay admission bounds pending HTTP responses, descriptors, pre-authentication peers and rejected-session memory. HTTP setup and the complete mutual handshake have deadlines. Peer lifetime cancellation closes channels and aborts their pumps; authenticated viewer slots are released when controls end even if capture is paused.

A dedicated native host refreshes its local trust store before admission and checks credential, grant status and scopes during active sessions. Failed trust refresh refuses new admission; existing sessions use the documented bounded freshness grace. Input/file/clipboard permissions come from the owner grant, not the signaling response.

Direct admission revalidates the exact grant after mutual proof and before session intent or media. Its independent supervisor closes the connection when the admitted credential or permissions change, even with idle controls or a stalled video send. The check interval is one second; an unreadable store keeps only the last successfully read grant for at most five seconds. Another device's unchanged grant remains connected.

## Credential storage

- Endpoint trust credentials and VNC/RDP passwords are sealed with `SecretCipher`.
- Configuration and per-profile routing credentials are sealed at their storage boundaries; POSIX files use mode `0600` where supported.
- Desktop custody uses a random local 32-byte key at `~/.lumina/credential.key`; Android wraps its data key with Android Keystore; iOS uses a this-device-only Keychain item.
- Browser invitation credentials stay in current-page memory and the private fragment. They are not saved as browser recent-host metadata.

Private pairing exports contain credentials and must be handled as private files or clipboard content. Logs and diagnostic probes must not print them.

## Verification boundaries

Deterministic regression gates cover real native control admission, queued revocation, header tampering, direct QUIC authenticated media, production browser host/viewer mutual proofs, invitation rotation/expiry and Rust/browser wire interoperability over process pipes. The explicit Node interoperability test is a wire compatibility gate, not a physical browser WebRTC or cross-network acceptance run.

Run the browser suite with `node --test app/web/test/*.test.mjs`. Run the explicit native/browser wire gate with `cargo test --locked -j2 -p lumina-transport --test web_handshake_interop -- --ignored`. Physical device acceptance, hostile network testing and independent protocol review remain separate release gates.

## Responsible disclosure

Do not report credentials or vulnerabilities in public issues. Use [GitHub private vulnerability reporting](https://github.com/bernaferrari/lumina/security/advisories/new) with a description and reproduction.
