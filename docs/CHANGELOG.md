# Changelog

## Unreleased — 0.1.1 candidate

### Security

- Approval compares a fresh TLS session binding on both devices. Certificate pinning remains required after pairing.
- Ask-to-connect is opt-in. Owners can decline, allow viewing, or allow keyboard, mouse and clipboard control. Approval does not grant file access or administration.
- File browsing and folder transfers exclude hidden configuration, credentials, application state and startup locations.
- Host pairing records are encrypted and existing identities migrate without being recreated.
- Concurrent TLS handshakes have bounded admission budgets; authenticated sessions have a separate viewer limit.
- Relay support-code redemption is atomic. Enrollment requires operator authorization or the existing device token. Request concurrency, deadlines, aggregate rates and IPv6 subnet budgets are bounded.
- Credential envelopes identify their cipher; cryptographic errors cannot silently select another implementation.

### Interaction

- Phone and desktop keyboards expose a visible live typing field. Committed text goes to the remote computer immediately; unfinished IME composition stays local.
- Live typing disables autocorrection and automatic capitalization and requests a keyboard without suggestions. Desktop modifier buttons also apply to the live field.
- Explicit text submission and its delivery receipts remain available separately. The live field retains no typed history.

### Reliability

- Android excludes device-bound credentials from cloud backup and device transfer. An unreadable restored key is retained for diagnosis and replaced once; transient storage errors preserve it.
- Native iOS pages share app-lock state and close their factory ViewModels when popped. Face ID includes its required usage description.
- Touch coordinates follow the current canvas dimensions after resize or rotation.
- Pointer motion updates a dedicated flow instead of copying the full session state.
- Kotlin and Rust input implementations use the same Unicode and key-chord wire fixture.
- Reconnect waits for disposal before reopening a reused protocol engine.
- Retained invitations can be checked against encrypted trust in both compact and relay formats.
- macOS menu-bar icons use the system's monochrome template rendering, configured before AWT starts.

### Maintenance

- Default Cargo builds select production crates; optional demos remain available explicitly.
- Architecture documentation describes the implemented transport and ownership boundaries.
- Installer, updater and packaging regression scripts run in CI. Android CI includes lint and release assembly.
- Shared UI strings are being moved into Compose resources, including settings, permission prompts, transfer states and accessibility descriptions.
- The default Omarchy installer verifies a signed stable package; building from source is an explicit option. Reinstalling refuses active hosts and preserves pairing.

### Release gates

This entry describes source changes, not a published package or completed acceptance campaign. Public installation requires a public repository and a tagged, verified release. macOS distribution remains gated on Developer ID and notarization credentials.
