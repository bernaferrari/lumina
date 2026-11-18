# 001 Restore the release checks

Planned at `6f7991d0`, November 17, 2026. P0, medium effort, medium fix risk. No code dependencies. Use local verification for this pass.

The Rust tests passed on macOS, and three local checks still fail independently. Clippy rejects the VNC crate, cargo-deny rejects the dependency graph, and a clean website production build refuses its Next.js version. Restore trustworthy feedback before changing session orchestration.

## Scope and current state

- `rust/lumina-vnc/src/client.rs:498` zips fixed-size four-byte chunks for pixel conversion. `rust/lumina-vnc/src/vencrypt.rs:42` does the same for negotiation values. Clippy 1.99.1 denies the current calls.
- `rust/Cargo.toml`, crate manifests, `rust/Cargo.lock`, `deny.toml`, and any directly required Rust dependency adapter are in scope. The observed lock contains `libsqlite3-sys 0.38.2` through rusqlite/r2d2_sqlite, `libz-sys 1.1.29` through flate2, `rustix 1.1.5`, and `chrono 0.4.45`. `deny.toml` rejects the Blue Oak license on Gliff's two minicbor dependencies.
- `website/package.json` and `website/pnpm-lock.yaml` lock Next 16.4.0. A clean production build prerenders successfully then reports `SecurityFatalError`. Keep the existing Next/Fumadocs routes and use the existing docs smoke as the behavior check.
- `rust-toolchain.toml`, `plans/` and generated pseudo-locale resources are in scope for check changes. Keep release credentials, publishing, hosted automation and unrelated app features outside this work.

Before editing, compare these code and dependency anchors against the current branch with `git diff 6f7991d0..HEAD -- rust website deny.toml .github/workflows/ci.yml`. If a dependency or fixed version moved, verify the current advisory and adapt that part to the live graph. Keep independent changes easy to revert.

## Work

1. Use checked fixed-size slice operations in the two VNC call sites. Keep rectangle and negotiation behavior covered by current tests. Run `cargo test --locked --manifest-path rust/Cargo.toml -p lumina-vnc`, then `cargo clippy --locked --workspace --manifest-path rust/Cargo.toml -- -D warnings`. Continue through any further project-owned warnings reported on the qualified toolchain.
2. Upgrade the dependency lines to fixed versions in the locked graph. For SQLite, check bundled builds of both relay and host, including the r2d2 pairing. For zlib, check the actual feature graph in native host, viewer and web-gateway builds. Review build/cache access if a build with the affected version and compiler helper received secrets. Scope license approval to reviewed dependencies and record the licensing decision. Record chrono migration or an expiring exception with reachable owners. Run `cargo deny --manifest-path rust/Cargo.toml check` and `cargo test --locked --workspace --manifest-path rust/Cargo.toml`; both should exit zero.
3. Pin a patched compatible Next release and matching lint config using a frozen lockfile. Check other reachable production advisories. Keep build-only packages in the proper dependency set once their build use is verified. From `website/` expect zero from `pnpm install --frozen-lockfile`, `pnpm lint`, `pnpm typecheck`, `pnpm build` and `pnpm test:docs`. Save the audit summary and any reviewed dispositions alongside the candidate verification.
4. Regenerate pseudo-localization from base resources and verify the key-parity test. Use `./scripts/bindgen-kotlin.sh` before `./gradlew :shared:ui:desktopTest -Plumina.nativeProfile=debug --no-daemon`. Triage independent failed assertions with the actual session/receipt handlers before changing expected behavior. Run `CI=1 python3 scripts/test-workflows.py`.
5. Record the checks by candidate SHA and platform. Keep the exact Rust toolchain, relevant feature sets and package inputs in the release evidence.

Ready when local commands pass, the website build and smoke pass with the locked graph, and the candidate has recorded results on its qualified platforms. A maintainer decision is needed if the only feasible remedy for an advisory or license rejection would expand the supported platform or licensing policy. References near dependency decisions should point to the applicable advisory and resolved feature path.

[RustSec SQLite](https://rustsec.org/advisories/RUSTSEC-2026-0459), [RustSec zlib build](https://rustsec.org/advisories/RUSTSEC-2026-0418), [RustSec rustix](https://rustsec.org/advisories/RUSTSEC-2026-0486), [Next maintainer advisory](https://github.com/advisories/GHSA-2464-fhr4-w9xw).
