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

Protocol version 2 runs a mutual X25519 handshake on the control channel before normal traffic. Both peers prove possession of the private credential. HKDF-SHA256 binds the ephemeral shared secret, credential and complete handshake transcript. Separate labels derive client-to-server and server-to-client control keys and the server-to-client video key. A peer public key that yields a non-contributory (all-zero) shared secret, such as one of the small-order Curve25519 points, is rejected before key derivation.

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

The local web gateway is a different trust boundary: it authenticates the native host and decrypts media before WebSocket delivery. The gateway and browser hop must be trusted. Do not expose a plaintext gateway WebSocket publicly or describe that hop as endpoint-to-browser encryption. Loopback is not a boundary on its own: the gateway requires an access token on every bind (generated per run unless supplied through `LUMINA_GATEWAY_ACCESS_TOKEN` or a 0600 `--access-token-file`), rejects Host headers other than localhost, loopback IPs, the bound IP or `--allowed-host` names (DNS rebinding), and accepts browser origins only from `--viewer-url` and `--allowed-origin`. The token reaches the viewer in a URL fragment, which is not sent to the static server.

The gateway requires a private `--pairing-file` exported for a non-legacy device. It uses that file's certificate pin, address and endpoint credential together. It rejects missing screen scope, invalid profiles, oversized files, symlinks and publicly readable files on POSIX systems. The desktop quick-share bundle enrolls this grant once and reuses the persistent host identity and private profile; it does not print a password or carry an endpoint credential in process arguments or environment variables.

## MoQ scope

The MoQ publishing path uses salted credential-derived video keys and authenticates packet headers. It does not implement the per-device mutual proof and directional encrypted control channel used by paired WebRTC. The paired native relay journey therefore requires WebRTC and gives a settings/update explanation for unsupported transport choices. MoQ unordered packet admission allows legitimate reordering and does not provide the strict monotonic replay policy of paired WebRTC/QUIC.

The dedicated host rejects shared `--moq-relay` publication whenever pairing is required or its trust store is configured. Shared publication is restricted to explicit anonymous loopback development; it cannot use a legacy or routing credential. This limitation is separate from the owned, already authenticated per-viewer MoQ bridge.

Do not use a relay-known routing password as a confidential MoQ key or interpret successful relay registration as endpoint authentication.

## Local safety and resource limits

Relay admission bounds pending HTTP responses, descriptors, pre-authentication peers and rejected-session memory. HTTP setup and the complete mutual handshake have deadlines. Peer lifetime cancellation closes channels and aborts their pumps; authenticated viewer slots are released when controls end even if capture is paused.

A dedicated native host refreshes its local trust store before admission and checks credential, grant status and scopes during active sessions. Failed trust refresh refuses new admission; existing sessions use the documented bounded freshness grace. Input/file/clipboard permissions come from the owner grant, not the signaling response.

Direct admission revalidates the exact grant after mutual proof and before session intent or media. Its independent supervisor closes the connection when the admitted credential or permissions change, even with idle controls or a stalled video send. The check interval is one second; an unreadable store keeps only the last successfully read grant for at most five seconds. Another device's unchanged grant remains connected.

### Direct listener

- Unvalidated QUIC Initials receive a stateless Retry. No handshake state exists for a source address until the peer proves it can receive there, so spoofed sources cannot consume handshake capacity.
- TLS handshakes run concurrently, so a stalled peer cannot block other viewers. At most 64 handshakes are in flight. Each must finish within 5 seconds. One source, meaning an IPv4 address or an IPv6 /64, may hold at most 8. Further attempts from that source are refused immediately.
- A connection that has completed TLS but not Lumina authentication does not hold a viewer slot. This includes an access request waiting up to a minute for the owner. These connections draw from a separate pre-authentication budget of 32, with at most 4 per source.
- A `--max-viewers` slot is taken only after mutual authentication and grant revalidation succeed. Unauthenticated peers therefore cannot lock paired devices out. Pre-authentication rejections are audited as `pre_auth_limit` or `pre_auth_source_limit`.

### Remote file access

Viewer-initiated file operations follow the policy in `lumina_core::file_browser`. This covers listing, download, upload, folder transfer and folder creation during upload. The policy is checked against the canonical path. A `..` component is refused before resolution. Symlinks are judged by the path they lead to, so a visible link into `~/.ssh`, into Lumina state or outside home is refused like its target.

Downloads open the checked leaf with `O_NOFOLLOW` beneath a directory walk that does not follow symlinks. Uploads create the leaf exclusively, so they never replace or follow an existing file or link.

- **Never read or written:**
  - anything outside home;
  - any hidden (dot-prefixed) path component;
  - Lumina state wherever it is configured: `~/.config/lumina`, `~/.lumina`, `~/.local/share/lumina`, `~/.local/state/lumina`, `$LUMINA_SHARING_DIR`, and the host's own `--identity-dir`, `--trust-store` and its sidecars, wrapping-key directory, audit log, and credential and pairing files. These stay protected even when configured in a visible folder such as the default relative `config/host-identity`;
  - well-known secret stores: `~/.ssh`, `~/.gnupg`, `~/.local/share/keyrings`, `~/.password-store`, `~/.aws`, `~/.kube`, `~/.docker`, `~/.netrc` and similar;
  - browser profiles and app sandboxes: `~/.mozilla`, Chromium-family config, `~/.var/app`, `~/snap`;
  - `Library`, `AppData`, `Applications` and `Startup`.
- **Never written**, even though some can be listed:
  - program and login-startup locations: `~/bin`, `~/.local/bin`, autostart entries, systemd user units, `environment.d`, Hyprland/UWSM config, shell rc and profile files, and `~/Library/LaunchAgents`.

Uploads therefore land only in visible user folders. Listings omit hidden entries, including in home, and omit entries the policy would refuse.

### TCP tunnels

`--allow-tunnels` is required, but it is not enough on its own. A device may open TCP tunnels only if its pairing record carries the `tunnels` scope. That scope is granted per device with `--pairing-allow-tunnels` at export, and it is never part of a default pairing or an approved access request. The host re-checks the device's live, unrevoked grant for that scope on every tunnel stream before reading its header or dialing. Revoking the device, or re-pairing it without the scope, refuses the next tunnel open on a session that is already connected. Anonymous loopback development follows `--allow-tunnels` directly.

## Linux virtual input permission

Decision: on Omarchy/Hyprland, remote keyboard and mouse use a user-writable `/dev/uinput`, granted only by an explicit, administrator-approved `lumina-omarchy setup-input`. The ordinary installer never changes it.

- **Grant.** A udev rule (`/etc/udev/rules.d/70-lumina-uinput.rules`) sets `/dev/uinput` to group `lumina-input`, mode `0660`; `/etc/modules-load.d/lumina-uinput.conf` loads `uinput` at boot; the installing user is added to `lumina-input`. No physical input device (`/dev/input/*`) is granted.
- **Need.** Wayland compositors, Hyprland included, offer ordinary clients no general way to inject input into other applications. The host creates a kernel virtual keyboard and pointer through `uinput`, which requires write access to `/dev/uinput`.
- **Risk.** The permission is held by the user account, not by the Lumina host binary. Any process running as that user can synthesize keystrokes and pointer input into the desktop session, including while Lumina is not running. Code already running as the user can read that user's data and drive their session in other ways, so the added capability against a same-user attacker is limited, but it is a real broadening: input injection becomes trivial and remains available after the host stops.
- **Mitigations.** The grant is opt-in and visible: it requires administrator approval, applies only to the user who ran it, and covers only `/dev/uinput`. Without it, screen sharing still works and remote input stays off. `lumina-omarchy remove` (after asking) deletes the rule, the module file and the `lumina-input` group and re-applies udev rules; declining prints the exact commands instead.
- **Narrower alternative, not implemented.** A small privileged helper, for example a socket-activated system service that opens `/dev/uinput` and passes the descriptor only to a verified Lumina host process, would keep other same-user programs from injecting input. Lumina does not ship such a helper; it is future work, and until then the group grant above is the accepted trade-off.

## Credential storage

- Endpoint trust credentials and VNC/RDP passwords are sealed with `SecretCipher`.
- Configuration and per-profile routing credentials are sealed at their storage boundaries; POSIX files use mode `0600` where supported.
- Desktop custody uses a random local 32-byte key at `~/.lumina/credential.key`; Android wraps its data key with Android Keystore; iOS uses a this-device-only Keychain item.
- Browser invitation credentials stay in current-page memory and the private fragment. They are not saved as browser recent-host metadata.
- **Host trust store (`device-trust.json`).** This file holds every paired device's credential and is sealed with ChaCha20-Poly1305 in a versioned format: `lumina-trust:v3:<key source>:<key id>:<sealed payload>`. The header is authenticated as associated data, so the file cannot be re-labelled to point at another key.
  - **Wrapping key location.** The key is held in the macOS login Keychain or, on Linux, in the Secret Service login keyring.
  - **File fallback.** If neither store is reachable, the key is a `0600` file in a `0700` directory separate from the store: `$XDG_DATA_HOME/lumina/trust-keys` by default, or `LUMINA_TRUST_KEY_DIR`. The host logs this fallback explicitly. `LUMINA_TRUST_KEY_STORE=file` selects the file store on purpose.
  - **Migration.** Plaintext stores and v2 stores are re-sealed on first read. A v2 store kept its key in a `.key` file beside the store; that file is removed after migration.
  - **Failure handling.** A missing, locked or wrong key fails closed and admits no one. The error names the key source and id, and the store file is left unchanged. To recover, unlock or restore the key. Alternatively, move the store aside and pair the devices again.
- **Rotation credentials.** A credential supplied to `--rotate-device` through `--rotation-credential-file` must contain at least 32 bytes of non-repetitive, base64- or hex-encoded key material. It is never printed. Only a freshly generated credential is printed, once.

Private pairing exports contain credentials and must be handled as private files or clipboard content. Logs and diagnostic probes must not print them.

## Verification boundaries

Deterministic regression gates cover real native control admission, queued revocation, header tampering, direct QUIC authenticated media, production browser host/viewer mutual proofs, invitation rotation/expiry and Rust/browser wire interoperability over process pipes. The explicit Node interoperability test is a wire compatibility gate, not a physical browser WebRTC or cross-network acceptance run.

Run the browser suite with `node --test app/web/test/*.test.mjs`. Run the explicit native/browser wire gate with `cargo test --locked -j2 -p lumina-transport --test web_handshake_interop -- --ignored`. Physical device acceptance, hostile network testing and independent protocol review remain separate release gates.

## Responsible disclosure

Do not report credentials or vulnerabilities in public issues. Use [GitHub private vulnerability reporting](https://github.com/bernaferrari/lumina/security/advisories/new) with a description and reproduction.
