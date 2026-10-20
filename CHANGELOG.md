# Changelog

All notable changes to Lumina are recorded here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and Lumina uses
[Semantic Versioning](https://semver.org/spec/v2.0.0.html).

An entry describes source changes. It is not evidence that a signed package was
published or that a release gate passed; see the
[release checklist](docs/RELEASE_CHECKLIST.md) and
[capability evidence](docs/CAPABILITY_EVIDENCE.md) for those.

## [Unreleased]

### Added

- [docs/PROTOCOL.md](docs/PROTOCOL.md): the wire protocol and security design as
  implemented (identities and pinning, invitations, ask-to-connect, the
  authenticated handshake, records, channels, relay, at-rest storage, file
  policy, limits and the threat model), written for outside review.
- CI runs a headless end-to-end session against the real host agent and the
  native viewer engine: pair, connect, decode the host's picture, deliver input
  to the host, disconnect and reconnect.
- CI fuzzes every parser of untrusted bytes (`rust/fuzz`).
- Uploads to a host are limited to 16 GiB per file and 64 GiB per connection,
  and must leave free disk space (5% of the disk, 1 to 4 GiB). The host agent
  takes `--max-upload-file-size`, `--max-upload-session-size` and
  `--upload-free-space-reserve`. Directory listings stop at 10,000 entries.

### Changed

- A plain `cargo build` in `rust/` builds only the shipping product. The browser
  gateways are optional and the MoQ transport is labelled experimental.
- With developer mode off, a MoQ transport choice stored earlier is ignored and
  the connection negotiates as Auto.

### Removed

- The standalone `lumina-viewer` demo, and the camera (`--source camera`) and
  XDamage capture backends, which were never implemented.
- The unshipped `str0m-webrtc` build option. It had no authenticated
  handshake, so every relay session through it failed, and it no longer built.
- The unused audio key labels (`lumina-v1/audio/s2c`, `lumina-v1/audio/c2s`).
  Audio has always used the control keys.

### Fixed

- The apps import pairings that grant theme, system or tunnel access.
- The apps read pairing links the way the host checks them: a link that repeats
  a field, or has no device identity, is refused with a message saying so, and
  a link may list up to 16 permissions, with names the app does not know
  granting nothing instead of failing the import.
- Connecting to a VNC server that offers macOS login no longer crashes.
- macOS login over VNC follows Apple's protocol: the key exchange uses the
  server's own parameters and the username and password are sent encrypted with
  AES-128. Weak or malformed server parameters are refused, and a username or
  password longer than 63 bytes is reported as an error instead of being cut.
- Ask-to-connect accepts only one spelling of each hex value.
- Chat messages, handoff notes, typed text, smart-card and printer requests and
  TURN credentials no longer appear in logs.
- Remote file access no longer reveals whether a path outside the shared folders
  exists, and refuses uploads of PowerShell profiles and desktop launchers.
  Received file names lose right-to-left overrides and invisible characters.
  Uploads are created inside a folder opened without following symlinks, and
  `~/.lumina/incoming` is private to its owner. The phone and tablet hosts
  protect their certificate and credential key from remote file access.

### Security

- Relay signaling roles are enforced. Each relay session has a viewer token and
  a separate host token that only the host's pending poll receives. Only the
  viewer may post the offer, only the host the answer, and both are write-once
  (`409 signal_already_set`).
- A relay session can have one pending handoff at a time, and a device can have
  at most 32 open relay sessions (`429 device_session_cap`). The host agent
  serves the first 128 pending sessions instead of dropping the whole list.
- Rotating the relay password needs the device owner token
  (`403 rotation_requires_owner` without it). The apps send it.
- A few network sources can no longer use up the relay's global request budget:
  once it is half spent, each source is held to a fair share, so exhausting it
  takes at least 65 sources.
- Failed support-code redemptions count as authentication failures and share a
  relay-wide limit of 60 per minute. Support codes now expire after 10 minutes,
  and a device keeps at most four live codes.
- Queued viewers, uncollected promotions, pending handoffs, signaling rooms and
  SSO state are all evicted or capped.
- SSO `/v1/auth/sso/verify` requires a single-use nonce from the new
  `/v1/auth/sso/nonce` endpoint (`400 sso_nonce_required` without one).
- Session handshake version 3. A viewer that holds a pin binds the handshake
  to the TLS connection (direct) or to both DTLS fingerprints (relay) and
  requires the host to sign it with its pinned certificate's key, so a relay that
  rewrites fingerprints, or anyone holding a leaked pairing credential, can no
  longer impersonate the host on relay sessions. Such a viewer never falls back
  to the old handshake. Hosts still answer version 2 for browser peers.
  **Upgrade hosts before viewers:** a new viewer cannot connect to an older host.
- Before authentication the control channel carries only handshake and
  ask-to-connect messages, at most 16 KiB each, and after it those kinds are
  refused, in both directions. Kinds 56 to 58 can no longer be read under the
  other phase's meaning. Handshake messages are parsed under the JSON limits,
  and a legacy access request is refused without being parsed.
- Viewer audio is played on the host only for sessions with input permission,
  and changing the host's scroll direction needs input too. Session transfer
  records need view permission and are validated before they reach the audit
  log.
- MoQ control-only sessions authenticate like direct sessions before any
  control traffic and take a viewer slot only afterwards.
- A trust store older than the last one the host wrote, or a plaintext or v2
  file put in place of a sealed store, is refused, so restoring an earlier copy
  cannot bring back a revoked device.
- TCP tunnels reach only the host's loopback services unless `--tunnel-allow`
  adds address ranges, checked against every resolved address. A tunnel must
  send its header within 5 seconds, and a connection holds at most 16 tunnels.
  Viewers that used the SOCKS proxy to reach other machines on the host's
  network need `--tunnel-allow` on the host.
- The phone and tablet host gives an invitation one viewer place: another
  holder of the invitation can no longer take over a connected viewer, while
  the owner can still reconnect after a network drop. A peer that connects and
  stalls no longer delays the next viewer.
- WebRTC control writes have the same 3-second deadline as QUIC.

## [0.1.1] - Unreleased

The first public release: an Omarchy (Hyprland) sharing host and native viewers.
The tag is cut by following the release commands in
[docs/DISTRIBUTION.md](docs/DISTRIBUTION.md#cutting-a-release).

### Added

- **Omarchy host.** Share an Omarchy computer from its bar. A one-line installer
  verifies the signed stable package, installs the host, the bar module and a
  deferred updater, and checks capture and input permissions. The host follows the
  computer's theme, including all built-in Omarchy themes.
- **Viewers on every device.** Connect from Android, iPhone and iPad, macOS,
  Windows and Linux. iOS 26 uses native navigation; earlier iOS versions use the
  shared interface. An optional browser viewer works through a local bridge.
- **Desktop controls, not just pixels.** Switch workspaces, find and focus windows,
  lift a window from the picture to move, swap, resize or close it, open apps and
  use the Omarchy menu, with or without video.
- **Keyboard, pointer and touch.** Type with the phone keyboard in a live typing
  field, send text, use desktop shortcuts and modifier keys, and control the
  pointer with direct touch or an inertial trackpad.
- **Pairing without an account.** Pair by scanning a QR code from inside the app,
  confirm a short security code on both devices, and reconnect with the saved
  identity. Ask-to-connect lets the owner allow viewing only, full control, or full
  control with file transfer.
- **File transfer and received files.** Move files and folders in an authenticated
  session; received files stay available after the session ends.
- **Session tools.** Clipboard sync, screenshots and recordings, computer sound,
  picture-in-picture on Android, and optional movable performance graphs.
- **Connections beyond the LAN.** A self-hostable relay for signaling and TURN,
  with operator enrollment and support codes.
- **Other hosts.** Sunshine/Moonlight-compatible streaming and VNC/RDP connections
  for computers that are not running the Lumina host.

### Security

- Ask-to-connect approval compares a six-digit code. Both devices derive it with a
  commit-then-reveal exchange that covers each side's TLS session, so an attacker in
  the middle gets one guess per attempt and cannot grind codes offline. Older
  devices are told to update and never receive a weaker prompt. Certificate pinning
  remains required after pairing.
- Ask-to-connect is opt-in, and every prompt defaults to Decline. Owners can allow
  viewing, full control (keyboard, mouse and clipboard), or full control with file
  transfer. Approval never grants app launch, theme, system controls, tunnels or
  administration. Several devices can wait at once, with per-device limits, so one
  noisy device cannot crowd out another.
- File browsing and folder transfers exclude hidden configuration, credentials,
  application state and startup locations.
- Host pairing records are encrypted, and existing identities migrate without being
  recreated. Credential envelopes identify their cipher; cryptographic errors cannot
  silently select another implementation.
- Concurrent TLS handshakes have bounded admission budgets; authenticated sessions
  have a separate viewer limit.
- Relay support-code redemption is atomic. Enrollment requires operator
  authorization or the existing device token. Request concurrency, deadlines,
  aggregate rates and IPv6 subnet budgets are bounded.
- Android excludes device-bound credentials from cloud backup and device transfer.
  If a restored or reset phone can no longer unlock its saved computers, Lumina
  replaces the key once, keeps the unreadable copy for diagnosis, and tells the user
  to pair again instead of failing silently.
- The Omarchy input permission (`/dev/uinput` for the `lumina-input` group) is an
  explicit, documented trade-off; removing Lumina reverts it.

### Changed

- Android targets API level 36. Release builds are shrunk and optimized with R8 and
  signed from credentials supplied outside the repository.
- iOS bundle versions follow the project version.
- The apps build on stable Compose Multiplatform 1.12.2 and Navigation 3 1.1.2;
  Material 3 stays on a pre-release until a stable version has the menus Lumina uses.
- Reinstalling the Omarchy host refuses to replace a running host and preserves
  pairing. Building from source is an explicit option.
- The Omarchy installer refuses to run as root, does nothing if its download is
  cut short, can pin a release with `LUMINA_REF=vX.Y.Z`, and never runs a partial
  `pacman -Sy` upgrade; a stale package database asks for `sudo pacman -Syu`.
- `lumina-omarchy remove` now removes everything Lumina installed, including the
  automatic updater, the sharing service and, after confirmation, the input
  permission. It also removes this computer's identity and paired devices unless
  `--keep-pairings` is given.

### Fixed

- Touch coordinates follow the current canvas size after resize or rotation.
- Reconnect waits for the previous session to close before reopening it.
- Incomplete downloads no longer overwrite received files.
- Desktop no longer crashes when a link opens while it is running.
- macOS menu-bar icons use the system's monochrome template rendering.

### Release gates

Public installation requires a public repository and a tagged, verified release.
macOS distribution remains gated on Developer ID and notarization credentials;
Android and iOS store distribution are not part of this release.

[Unreleased]: https://github.com/bernaferrari/lumina/compare/v0.1.1...HEAD
[0.1.1]: https://github.com/bernaferrari/lumina/releases/tag/v0.1.1
