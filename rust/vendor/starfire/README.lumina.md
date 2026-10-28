# Lumina security patch of Starfire

Source: https://github.com/Remade-With-Rust/starfire
Revision: b61b135a1154c57d2fbc87ff761ed2746a29cb80 (Apache-2.0).

Only the four crates required by the protocol core and its fixture tests are
included. The original SPDX headers, license policy and protocol fixtures are
preserved. No generated build products are included.

Local changes: quick-xml 0.41 (RUSTSEC-2026-0194/0195 fixes), the corresponding
text/entity event API adaptation with entity compatibility tests, and bounded
HTTP/HTTPS reads before parsing. The protocol revision and cryptography are
unchanged. Keep these patches when refreshing from upstream; remove this copy
when an audited upstream revision includes the same fixes.

Focused tests:
`cargo test --manifest-path rust/vendor/starfire/Cargo.toml --workspace`

The parser release addresses the official advisories:
- https://rustsec.org/advisories/RUSTSEC-2026-0194.html
- https://rustsec.org/advisories/RUSTSEC-2026-0195.html

Control bodies are capped at 1 MiB, headers at 16 KiB, and the total wire read at
those combined limits plus the header separator. Reads consume at most one
extra byte to detect overflow. These limits cover pre-PIN HTTP and HTTPS
pairing as well as paired control requests.

Additional security dependency migration: p256 now uses the existing workspace
SSPI pin 0.14.0-rc.14 so all callers use patched crypto-bigint >=0.7.6
(RUSTSEC-2026-0387). An independent ring verifier checks that client signatures
remain DER-encoded P-256/SHA-256 and reject a modified message. No primitives
are modified locally; the existing RDP/RSA dependencies are retained.
