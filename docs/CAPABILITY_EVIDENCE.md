# Capability and evidence manifest

The machine-readable source of truth is [`CAPABILITY_EVIDENCE.json`](CAPABILITY_EVIDENCE.json).
It covers Sunshine, companion synchronization, native session safety, and the
platform/release gates that constrain those claims.
It is versioned with the repository and records the platform, backend, build,
scenario, date, and result for each claim. The result vocabulary is deliberately
small:

- `verified` means the named scenario was directly exercised or covered by a
  focused automated test.
- `partial` means some of the scenario was exercised, with explicit limits.
- `unsupported` means the current implementation deliberately does not provide
  the capability.
- `unknown` means evidence is missing. It is not a passing result.

In particular, emulator/simulator evidence does not become physical-device
evidence, a CI compile does not become runtime equivalence, and a Tailscale lab
does not become public/off-site WAN acceptance.

## Connection support

| Connection | Available behavior | Qualification |
| --- | --- | --- |
| Lumina native | Shares video and exposes input, audio, clipboard and file capabilities granted by the host. | The Arch/Omarchy synthetic viewer test covers pairing, decoded pictures, fixture input and teardown. An exact signed release and physical viewer acceptance are pending. |
| Browser viewer and browser host | Browser screen sharing is view-only. The endpoints select a codec from their shared support. The viewer checks the selected codec before enabling controls on native and gateway connections. | Browser fixtures and Rust/browser encrypted interoperability passed. Physical browser and remote relay acceptance are pending. |
| VNC | Shows the desktop or selected VNC output. Clipboard supports text, plus images when the server negotiates Extended Clipboard or the SSH sidecar supports them. Finder transfers require SFTP. | Rust loopback and app recovery tests cover connection ownership. Live server and physical viewer acceptance are pending. |
| RDP | Shows the negotiated composite desktop. Supports input, text clipboard and file transfer through the Lumina share or OpenSSH. Audio and individual monitor selection are unavailable. | Rust share and app adapter tests cover those paths. A current physical Windows pairing and viewer acceptance are pending. |
| Sunshine | Capability claims depend on the viewer platform and negotiated codec. | See the platform-specific entries in the evidence manifest. |

Use this matrix for product capability wording. Use the [distribution checklist](RELEASE_CHECKLIST.md) for packaged builds and publishing.

The local identity helpers are intentionally narrower than capability evidence:

- `./scripts/release-metadata.sh --check` checks that version sources agree; it
  does not build or sign anything.
- `./scripts/artifact-identity.sh --artifact NAME=PATH ...` hashes explicit
  existing files and records source/toolchain identity; it does not prove that
  an artifact was built, tested, installed, or trusted.
- `./scripts/support-bundle.sh` packages an explicit allowlist of metadata and
  generated evidence; it does not turn missing runtime evidence into a pass.
- `./scripts/package-desktop.sh` is a local unsigned packaging path for the
  current desktop OS. It does not provide a signed installer, a packaged iOS
  app, or store/release validation.

For a privacy-safe build identity and diagnostics archive, run:

```bash
./scripts/support-bundle.sh
```

The archive records the product version, Git identity, OS, architecture, kernel,
and allowlisted generated quality evidence. It excludes logs, environment
variables, credentials, account identifiers, addresses, hostnames, clipboard
contents, screenshots, endpoints, and user files. The script's `system.json`
build identity is descriptive evidence for the captured archive, not proof of
runtime support, CI status, physical-device behavior, off-site networking,
signing, or distribution readiness.
