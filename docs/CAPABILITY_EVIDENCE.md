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

For a privacy-safe build identity and diagnostics archive, run:

```bash
./scripts/support-bundle.sh
```

The archive records the product version, Git identity, OS, architecture, kernel,
and allowlisted generated quality evidence. It excludes logs, environment
variables, credentials, account identifiers, addresses, hostnames, clipboard
contents, screenshots, endpoints, and user files. The script's `system.json`
build identity is descriptive evidence for the captured archive, not proof of
runtime support.
