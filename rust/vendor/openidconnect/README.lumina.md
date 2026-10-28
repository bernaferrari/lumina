# Lumina security dependency patch of openidconnect 4.0.1

Source: https://crates.io/crates/openidconnect/4.0.1
Repository: https://github.com/ramosbugs/openidconnect-rs
Release source commit: b639b5d39eac6903238867aeb2b29326502e6b26 (MIT).

This is the published 4.0.1 source, license, examples and tests, without build
products or generated lockfiles. Only the p256 and p384 requirements change
from 0.13 to the 0.14.0-rc.14 versions already pinned by SSPI in this
workspace (stable 0.14 conflicts with SSPI's exact pins). This
matches the maintainers' migration in upstream main (verified at commit
e20ddbb01ca68356f2979bc125f5613ab45b4e7e), without importing the unrelated
unreleased 4.1 changes. It removes crypto-bigint 0.5 from the graph so the
RUSTSEC-2026-0387 fixes in crypto-bigint >=0.7.6 cover all callers.

RSA remains on the existing release and accepted advisory policy.
No cryptographic primitives are patched locally.

Validation: upstream ECDSA/JWK signature verification fixtures and the relay's
SSO tests. Remove this copy when a compatible published upstream release
carries the same dependency migration.
