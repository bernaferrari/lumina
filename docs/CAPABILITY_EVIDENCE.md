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
