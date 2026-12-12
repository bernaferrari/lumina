# Security

This page summarizes Lumina's security properties and their limits. The precise
wire formats, key schedule, admission budgets and threat model are in
[PROTOCOL.md](PROTOCOL.md); the paired relay handshake is also summarized in
[Paired relay protocol](PAIRED_RELAY_PROTOCOL.md).

## Trust model: routing versus endpoint credentials

A paired Lumina connection has two separate credentials:

- **Routing authorization:** the relay device password, support code and session
  token let a relay arrange a connection. The relay knows these values.
- **Endpoint authorization:** a random private credential from the host's local
  pairing store, or an invitation created by the capture owner. It is never sent
  to relay registration, session minting or signaling.

Routing credentials never authenticate an endpoint. A relay-provided certificate,
`sessionSecret`, routing password or connection code cannot replace a confirmed
local pairing and its pinned certificate identity, and does not by itself
authorize screen, input, clipboard or file access. Native paired relay
connections require that local pairing and WebRTC. On those relay sessions, as on
direct QUIC, the viewer authenticates the host by its pinned certificate: the
handshake binds both DTLS fingerprints as signalled, and the host signs it with
its certificate's key. A compromised relay that also holds a leaked pairing
credential still cannot impersonate the host (see [PROTOCOL.md](PROTOCOL.md)).
Browser viewers and browser-screen pairings have no pin; they authenticate the
host by the credential alone.

Relay exports may include a validated routing device code and relay address.
`--relay-routing-password-file` reads a bounded private routing credential into
those routing fields only; it never supplies an endpoint handshake credential or
media key.

The relay can observe endpoint addresses, timing, packet sizes and connection
metadata, and it can deny or delay service. Endpoint authentication and
authenticated records protect paired session contents and mutations from an
operator that controls routing but does not hold the private pairing credential.

WebRTC peers contact the ICE servers advertised by the relay. A STUN service
can observe the requesting public address and timing. With no STUN environment
settings, the standalone relay advertises Google's public STUN service.
Development Compose also advertises it. To use private infrastructure or
host-only ICE, see [Choosing ICE servers](DISTRIBUTION.md#choosing-ice-servers).
Direct QUIC sessions do not use WebRTC address discovery.

## Authenticated session protocol

A mutual post-quantum hybrid (`X25519 + ML-KEM-768`, FIPS 203, protocol version 1)
handshake runs on the control channel before normal traffic across both native
and browser peers. HKDF-SHA256 extracts with the domain-separated combination of
both ephemeral shared secrets (`"lumina-v1/hybrid-x25519-mlkem768\0" || x25519_ss || mlkem768_ss`)
as salt and the private credential as input; each key is then expanded with its
own label and `SHA-256(transcript)`. Both peers prove possession of the
credential with HMAC proofs over that derivation. Separate labels derive the
client-to-server and server-to-client control keys and the server-to-client video
key; audio travels on the control keys. A peer X25519 public key that yields a
non-contributory (all-zero) shared secret is rejected before key derivation, and
ML-KEM-768 encapsulation validates the peer encapsulation key per FIPS 203 §7.2.

When a native viewer holds a host pin, it sets `bound: true`, which binds the
transcript to the outer channel (the TLS exporter on QUIC, both DTLS fingerprints
on WebRTC) and to the pinned host certificate, and requires the host to sign the
transcript with that certificate's key. A spliced channel breaks every proof, and
only the holder of the pinned key can complete the handshake as the host. Such a
viewer never falls back to unbound. Browser peers and browser-screen pairings use
the unbound mode (`bound: false`), still with full `X25519 + ML-KEM-768` hybrid
forward secrecy.

Before authentication only handshake and ask-to-connect messages exist on the
control channel, at most 16 KiB each; after it, those kinds are refused. Both
directions enforce this, so a message is never read under the other phase's
meaning.

Control records use ChaCha20-Poly1305 with independent, monotonic nonce counters
per direction. After authentication, receive admission rejects plaintext, forged
and replayed records. Closing a WebRTC connection rejects queued control records
as well as future ones.

Video records authenticate the complete 25-byte wire header as associated data:
magic, flags, timestamp, dimensions and payload length. The receiver rejects
stripped encryption flags and modified headers before decoder admission. Native
paired QUIC/WebRTC and browser viewers enforce strictly ordered receive
admission. The primitives follow [RFC 8439](https://www.rfc-editor.org/rfc/rfc8439).

Peers speaking any protocol version other than `1` are rejected with a
negotiation error. Authenticated paired sessions never fall back to empty
credentials, relay credentials or password-derived WebRTC video keys. Control
writes on QUIC and WebRTC have a 3-second deadline.

After authentication, QUIC and WebRTC exchange the same bounded, encrypted
session intent. The running host reports its selected encoder codec and accepted
resolution, frame rate and bitrate before viewer readiness. A provisional decoder
choice or an unacknowledged stream profile cannot authorize capture. Peers
without this exchange receive an update explanation.

## Pairing and host admission

The app's dedicated direct listener always starts with `--require-pairing`. An
empty trust store then admits no client, including on loopback, except a device
the owner approves through ask to connect (below), which is added to the store.
The bare, unconfigured CLI permits anonymous development only on a loopback bind.

Exporting a profile requires an explicit device identity and generates a fresh
endpoint credential. Retained `legacy` records, and credentials copied from
them, never authenticate direct or relay sessions, even after the old record is
revoked; they remain available to inspect, revoke or delete. Saved pairings pin
the full certificate fingerprint.

Effective permissions intersect host policy and the device's stored scopes.
Input, file and clipboard permissions come from the owner grant, never from a
signaling response. Viewer audio is played on the host, and the host's scroll
direction changed, only for sessions with input permission; a view-only session
is never heard.

A dedicated host refreshes its trust store before admission and revalidates the
exact grant after mutual proof and before session intent or media. A
per-connection supervisor checks every second and closes the connection when the
admitted credential or permissions change, even with idle controls or a stalled
video send. If the store becomes unreadable, new admission is refused and
existing sessions keep the last successfully read grant for at most five
seconds. Other devices' unchanged grants stay connected.

### Ask to connect (first contact)

`--ask-to-connect` lets a device that has no pairing ask the person at the host.
It is off by default and only takes effect together with `--require-pairing`.
The device has no certificate pin yet, so it accepts the certificate it is
shown. The owner then compares a six-digit security code on both screens.

The code comes from a commit-then-reveal exchange, as in ZRTP or Bluetooth
numeric comparison. The device sends a SHA-256 commitment to a random 32-byte
nonce. The host replies with its own nonce. Only then does the device reveal its
nonce. The host checks the commitment in constant time, and both sides hash a
domain label with these length-prefixed inputs: the TLS exporter value of the
connection as each side sees it, the SHA-256 of the host certificate as each
side sees it, the device name as sent, the commitment and both nonces. The code
is the first eight bytes of that hash, taken modulo 10⁶. An attacker in the
middle runs two TLS sessions, and each one's code depends on a nonce the attacker
had to fix before seeing the honest side's nonce. Each attempt therefore has a
one-in-a-million chance and cannot be computed in advance. A failed attempt
shows mismatching codes to the owner. Shared vectors live in
`shared/test-vectors/access-sas.json`.

The exchange is versioned (`MSG_ACCESS_ASK`, version 1). A host refuses a legacy
request or a different version with an explanation to update Lumina. A device
never falls back to the legacy request, and an older host does not recognize the
new message and never puts a question on screen. Messages are size-bounded. Each
connection runs the exchange at most once, and the host rejects a reused
commitment.

Every approval prompt defaults to **Decline**: the Omarchy panel's cursor, the
macOS list's preselected item and its Cancel button, and a notification with no
default action. The owner chooses **View only**, **Full control** (view,
keyboard and mouse, clipboard), or **Full control + files**. Approval never
grants app launch, theme, system controls, administration or tunnels; those
require a pairing link or settings.

Up to three questions can wait at once. Each source address (an IPv6 /64 counts
as one source) and each claimed device name holds at most one question. Each has
a limit of three requests per minute, and the host as a whole accepts at most
twelve requests per minute. A declined source, or one whose commitment check
fails, waits 30 seconds before it can ask again. A device names itself, so
prompts show that name in quotation marks as unverified, together with its
address.

### Direct listener limits

- Unvalidated QUIC Initials receive a stateless Retry. No handshake state exists
  for a source address until the peer proves it can receive there, so spoofed
  sources cannot consume handshake capacity.
- TLS handshakes run concurrently, so a stalled peer cannot block other viewers.
  At most 64 handshakes are in flight. Each must finish within 5 seconds. One
  source, meaning an IPv4 address or an IPv6 /64, may hold at most 8. Further
  attempts from that source are refused immediately.
- A connection that has completed TLS but not Lumina authentication does not
  hold a viewer slot. This includes an access request waiting for the owner
  (a 60-second answer window plus up to 10 seconds for the reveal). These
  connections draw from a separate pre-authentication budget of 32, with at most
  4 per source. Rejections are audited as `pre_auth_limit` or
  `pre_auth_source_limit`.
- A `--max-viewers` slot is taken only after mutual authentication and grant
  revalidation succeed, so unauthenticated peers cannot lock paired devices out.
  Authenticated viewer slots are released when controls end, even if capture is
  paused.

The relay applies its own admission bounds: pending HTTP responses, descriptors,
pre-authentication peers and rejected-session memory are bounded, and HTTP setup
and the full mutual handshake have deadlines.

## Invitations

**Native.** The embedded native host keeps authority in the running capture
owner, separate from viewer sessions. Copying an invitation creates a random
private credential, the selected permissions and a monotonic expiry deadline.
Expiry, explicit revocation and stopping capture close accepted connections. The
invitation's epoch timestamp only helps the receiving UI explain expiry; the
host's monotonic deadline is authoritative. An invitation has one viewer place:
another holder cannot take over a connected viewer, which is replaced only once it
has closed or gone silent for four seconds, so the owner can reconnect after a
network drop. Connection setup runs beside the accept loop, so a stalled peer
delays no one.

**Browser.** A browser host creates its private credential only when the owner
requests an invitation. The credential travels in the URL fragment, which is
stripped before any request and is never sent to the support-code API or
signaling. Browser invitations expire locally after at most five minutes, even
without incoming traffic. Browser screen sharing is view only.

In both cases a new invitation rotates the credential and retires the previous
grant, and a support code's relay expiry never extends the owner's grant. Send
invitations privately: anyone holding one can use its permissions until it
expires.

## Remote file access

Viewer-initiated file operations follow the policy in `lumina_core::file_browser`.
This covers listing, download, upload, folder transfer and folder creation during
upload. The policy is checked against the canonical path. A `..` component is
refused before resolution. Symlinks are judged by the path they lead to, so a
visible link into `~/.ssh`, into Lumina state or outside home is refused like its
target.

On Unix, downloads open the checked leaf with `O_NOFOLLOW` beneath a directory
walk that does not follow symlinks. Uploads create the leaf exclusively, so they
never replace or follow an existing file or link.

- **Never read or written:**
  - anything outside home;
  - any hidden (dot-prefixed) path component;
  - Lumina state wherever it is configured: `~/.config/lumina`, `~/.lumina`,
    `~/.local/share/lumina`, `~/.local/state/lumina`, `$LUMINA_SHARING_DIR`, and
    the host's own `--identity-dir`, `--trust-store` and its sidecars,
    wrapping-key directory, audit log, and credential and pairing files. These
    stay protected even when configured in a visible folder such as the default
    relative `config/host-identity`;
  - well-known secret stores: `~/.ssh`, `~/.gnupg`, `~/.local/share/keyrings`,
    `~/.password-store`, `~/.aws`, `~/.kube`, `~/.docker`, `~/.netrc` and
    similar;
  - browser profiles and app sandboxes: `~/.mozilla`, Chromium-family config,
    `~/.var/app`, `~/snap`;
  - `Library`, `AppData`, `Applications` and `Startup`.
- **Never written**, even though some can be listed:
  - program and login-startup locations: `~/bin`, `~/.local/bin`, autostart
    entries, systemd user units, `environment.d`, Hyprland/UWSM config, shell rc
    and profile files (including fish, `.xinitrc` and `.xprofile`), and
    `~/Library/LaunchAgents`.

- **Never written, additionally:** PowerShell profile folders under Documents
  (including OneDrive-redirected ones) and `.desktop` launchers placed directly on
  the desktop.

Uploads therefore land only in visible user folders. On Unix they are created
inside a destination folder opened without following symlinks, so a swapped
directory cannot redirect them, and `~/.lumina/incoming` is private to its owner.
File names lose control, right-to-left override and invisible characters. Each
file may be at most 16 GiB and each connection may upload at most 64 GiB, counted
on the bytes actually received, and an upload must leave free disk space (5% of
the disk, 1 to 4 GiB); the host agent takes `--max-upload-file-size`,
`--max-upload-session-size` and `--upload-free-space-reserve`. Listings omit
hidden entries, including in home, and omit entries the policy would refuse. A
listing stops at 10,000 entries, and a path that is missing, refused or outside
home gets the same answer, so its existence is not revealed. The phone and
tablet hosts protect their certificate and credential keys the same way.

## TCP tunnels

`--allow-tunnels` is required, but it is not enough on its own. A device may open
TCP tunnels only if its pairing record carries the `tunnels` scope. That scope is
granted per device with `--pairing-allow-tunnels` at export, and it is never part
of a default pairing or an approved access request. The host re-checks the
device's live, unrevoked grant for that scope on every tunnel stream before
reading its header or dialing. Revoking the device, or re-pairing it without the
scope, refuses the next tunnel open on a session that is already connected.
Anonymous loopback development follows `--allow-tunnels` directly.

A tunnel reaches only this host's loopback services unless `--tunnel-allow` adds
address ranges (optionally per port); the check applies to every resolved
address, so a name cannot resolve its way past it. A tunnel must send its header
within five seconds, and a connection may hold at most 16 tunnels, so silent
streams neither block other tunnels nor accumulate.

## Web viewer and gateway trust

The page's JavaScript can read the invitation fragment, decrypted pixels and
session keys. **The viewer application's code origin must be trusted
independently of the relay operator.** Loading the viewer from a malicious
relay's website cannot protect secrets from that website, even when signaling
and media use authenticated encryption.

A trusted installation of the web viewer can select a separate HTTPS relay in
Advanced settings, or use the relay URL included in an owner invitation. The
relay must list that application origin in `RELAY_ALLOWED_ORIGINS`. The viewer's
CSP allows `https:`, `ws:` and `wss:` connections for this arrangement. This
separates the trusted application server from the routing service; it does not
authenticate downloaded JavaScript by itself.

OIDC sign-in requires the viewer and relay to share an origin. Open the viewer
served by the relay to sign in to an enterprise-managed computer.

The local web gateway (`lumina-web-gateway`, optional) is a different trust
boundary: it authenticates the native host and decrypts media before WebSocket
delivery, so the gateway and the browser hop must be trusted. Do not expose a
plaintext gateway WebSocket publicly or describe that hop as endpoint-to-browser
encryption.

- **Access token.** Loopback is not a boundary on its own: the gateway requires
  an access token on every bind, compared in constant time. It is generated per
  run unless supplied through `LUMINA_GATEWAY_ACCESS_TOKEN` or an owner-only
  `--access-token-file` (created `0600` when missing; group or other permission
  bits are rejected). `--access-token` on the command line also works but warns,
  because process arguments are visible to other users. The token reaches the
  viewer in a URL fragment, which is not sent to the static server.
- **Host and origin checks.** The gateway rejects Host headers other than
  localhost, loopback IPs, the bound IP (any IP literal when bound to an
  unspecified address) or `--allowed-host` names, which defeats DNS rebinding.
  It accepts browser origins only from `--viewer-url` and `--allowed-origin`;
  clients that send no Origin still need the token.
- **Pairing file.** The gateway requires a private `--pairing-file` exported for
  a non-legacy device and uses its certificate pin, address and endpoint
  credential together. It rejects missing screen scope, invalid profiles, files
  over 64 KiB, symlinks and, on POSIX systems, files with any group or other
  permission bits. The desktop quick-share bundle enrolls this grant once and
  reuses the persistent host identity and private profile; it never prints a
  password or passes an endpoint credential in process arguments or environment
  variables.

## MoQ (experimental)

MoQ is experimental: viewers offer it only in developer mode, and the host
publishes only with an explicit `--moq-relay`. The MoQ control stream runs the
same authenticated handshake as a direct session before any control traffic and
takes a viewer slot only afterwards. MoQ video uses salted credential-derived
keys and authenticates packet headers, but it has no forward secrecy, and its
unordered packet admission allows legitimate reordering and does not provide the
strict replay policy of paired QUIC/WebRTC. The paired native relay journey
therefore requires WebRTC and explains unsupported transport choices.

The dedicated host rejects `--moq-relay` whenever pairing is required or a trust
store is configured; shared MoQ publication is limited to anonymous loopback
development and cannot use a legacy or routing credential. Do not use a
relay-known routing password as a confidential MoQ key or treat successful relay
registration as endpoint authentication.

## Linux virtual input permission

Decision: on Omarchy/Hyprland, remote keyboard and mouse use a user-writable
`/dev/uinput`, granted only by an explicit, administrator-approved
`lumina-omarchy setup-input`. The ordinary installer never changes it.

- **Grant.** A udev rule (`/etc/udev/rules.d/70-lumina-uinput.rules`) sets
  `/dev/uinput` to group `lumina-input`, mode `0660`;
  `/etc/modules-load.d/lumina-uinput.conf` loads `uinput` at boot; the installing
  user is added to `lumina-input`. No physical input device (`/dev/input/*`) is
  granted.
- **Need.** Wayland compositors, Hyprland included, offer ordinary clients no
  general way to inject input into other applications. The host creates a kernel
  virtual keyboard and pointer through `uinput`, which requires write access to
  `/dev/uinput`.
- **Risk.** The permission is held by the user account, not by the Lumina host
  binary. Any process running as that user can synthesize keystrokes and pointer
  input into the desktop session, including while Lumina is not running. Code
  already running as the user can read that user's data and drive their session
  in other ways, so the added capability against a same-user attacker is
  limited, but it is a real broadening: input injection becomes trivial and
  remains available after the host stops.
- **Mitigations.** The grant is opt-in and visible: it requires administrator
  approval, applies only to the user who ran it, and covers only `/dev/uinput`.
  Without it, screen sharing still works and remote input stays off.
  `lumina-omarchy remove` (after asking) deletes the rule (unless it was edited
  by hand), the module file and the `lumina-input` group and re-applies udev
  rules; declining prints the exact commands instead.
- **Narrower alternative, not implemented.** A small privileged helper, for
  example a socket-activated system service that opens `/dev/uinput` and passes
  the descriptor only to a verified Lumina host process, would keep other
  same-user programs from injecting input. Lumina does not ship such a helper; it
  is future work, and until then the group grant above is the accepted
  trade-off.

## SSH server verification

Lumina verifies the server's SSH host key before sending credentials for a
tunnel or opening SFTP. On Android, iOS, and desktop, edit the saved computer
and paste the server's `SHA256:…` fingerprint into **SSH host key fingerprint**.
Get it from the server administrator or another trusted source. An
administrator can run `ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub` on the
server to obtain the fingerprint for its Ed25519 host key. Lumina shows the
fingerprint it sees when verification fails, so you can compare the two.
If the server rotates its key, verify the replacement before editing the pin.

Desktop can also verify direct OpenSSH entries in `~/.ssh/known_hosts` when
the profile has no pin. Set `LUMINA_SSH_KNOWN_HOSTS` to select a different
file. For ports other than 22, use `[host]:port` in the file. Lumina skips
certificate-authority entries and refuses keys listed as revoked in the
selected file, including keys that match a profile pin.

Android and iOS can import OpenSSH or PEM private keys from the computer editor.
Lumina stores the imported copy in app-private storage excluded from backups.
For a passphrase-protected key, enter its passphrase in the SSH password field.
Removing or replacing the key in the saved profile removes the imported copy
once no profile refers to it.

## VNC TLS server verification

When **Require TLS** is enabled, Lumina uses a certificate-backed VeNCrypt
subtype. Save a SHA-256 fingerprint from the server administrator in the VNC
profile. Lumina checks the certificate before sending the VNC sign-in response.
On a first connection without a fingerprint, the error shows the fingerprint
to compare with the one obtained independently. Verify certificate changes
before updating a saved fingerprint.

## Credential storage

**Viewer apps.**

- Saved endpoint credentials, VNC/RDP/SSH passwords, relay passwords and
  per-profile routing credentials are sealed with `SecretCipher` at their
  storage boundaries; POSIX files use mode `0600` where supported.
- Desktop custody uses a random local 32-byte key at `~/.lumina/credential.key`;
  Android wraps its data key with Android Keystore; iOS uses a this-device-only
  Keychain item.
- Browser invitation credentials stay in current-page memory and the private
  fragment. They are not saved as browser recent-host metadata.

**Host trust store (`device-trust.json`).** This file holds every paired
device's credential and is sealed with ChaCha20-Poly1305 in a versioned format:
`lumina-trust:v3:<key source>:<key id>:<sealed payload>`. The header is
authenticated as associated data, so the file cannot be re-labelled to point at
another key.

- **Wrapping key location.** The key is held in the macOS login Keychain or, on
  Linux, in the Secret Service login keyring.
- **File fallback.** If neither store is reachable, the key is a `0600` file in a
  `0700` directory separate from the store: `lumina/trust-keys` under the
  platform's local data directory (`$XDG_DATA_HOME` on Linux), or
  `LUMINA_TRUST_KEY_DIR`. The host logs this fallback explicitly.
  `LUMINA_TRUST_KEY_STORE=file` selects the file store on purpose.
  When no primary or recovery store exists, an unavailable OS revision record
  also selects a fresh file key. A synced key binding in the private key
  directory keeps that choice authoritative: an old store cannot restore its
  grants after the OS keyring recovers. Existing OS-backed stores and legacy
  migrations still require their revision records to be readable.
- **Migration.** Plaintext stores and v2 stores are re-sealed on first read. A
  v2 store kept its key in a `.key` file beside the store; that file is removed
  after migration. Once a store has been sealed, a plaintext or v2 file put in its
  place is refused.
- **Rollback.** Every write records the store's revision next to its wrapping key,
  and the host refuses a store older than that record, even one sealed under the
  same key. Restoring an earlier copy therefore cannot bring back a revoked
  device. A store created after the old one was moved aside starts above the
  record, so pairing again works. Writes sync an encrypted recovery candidate
  before advancing the durable revision record, then replace the primary.
  If replacement is interrupted after the revision advances, a validated
  recovery candidate completes that transaction. An unavailable revision
  record fails closed; a failed revision write is never reported as success.
  OS revision writes remain serialized even after a keyring timeout.
- **Failure handling.** A missing, locked or wrong key fails closed and admits no
  one. The error names the key source (and the key id when known), and the store
  file is left unchanged. To recover, unlock or restore the key, or move the
  store aside and pair the devices again.
- **Rotation credentials.** A credential supplied to `--rotate-device` through
  `--rotation-credential-file` must contain at least 32 bytes of
  non-repetitive, base64- or hex-encoded key material. It is never printed. Only
  a freshly generated credential is printed, once.

## Logs and diagnostics

Lumina's own log statements must not print credentials, tokens, pairing links or
free text typed by a remote user (chat, handoff notes, typed keys); they log
identifiers, lengths and outcomes instead. Credential-bearing records in the
host trust store have redacting `Debug` implementations. Output that exists to
show a secret is explicit and printed to stdout, not to the log:
`lumina-host-agent share pair` and `lumina-omarchy pair` print the pairing link
on request, `--export-pairing` writes a `0600` file and prints only its path,
`--rotate-device` prints a generated credential once, and the web gateway prints
its viewer URL (token in the fragment) at start.

This covers Lumina's code at default log levels. Setting `RUST_LOG=debug` or
`trace` also enables logging inside dependencies, which Lumina does not audit.
The app's interaction log is off unless developer mode and audit logging are both
enabled. `scripts/support-bundle.sh` collects an allowlist of build and health
metadata, not logs, configuration or credentials. Treat private pairing exports
as secrets, whether they are files or clipboard contents.

## Verification boundaries

Deterministic regression gates cover native control admission, queued
revocation, header tampering, direct QUIC authenticated media, production
browser host/viewer mutual proofs, invitation rotation and expiry, and
Rust/browser wire interoperability over process pipes. The Node interoperability
test is a wire-compatibility gate, not a physical browser WebRTC or
cross-network acceptance run.

```sh
node --test app/web/test/*.test.mjs
cargo test --locked -j2 --manifest-path rust/Cargo.toml -p lumina-transport \
  --test web_handshake_interop -- --ignored
```

Physical-device acceptance, hostile-network testing and independent protocol
review remain separate release gates.

## Responsible disclosure

Do not report credentials or vulnerabilities in public issues. Use
[GitHub private vulnerability reporting](https://github.com/bernaferrari/lumina/security/advisories/new)
with a description and reproduction.
