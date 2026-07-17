# Plan 002: Verify QUIC TLS handshake signatures like RDP/VNC

> **Executor instructions**: Follow this plan step by step. Run every
> verification command and confirm the expected result before moving to the
> next step. If anything in the "STOP conditions" section occurs, stop and
> report — do not improvise. When done, update the status row for this plan
> in `advisor-plans/README.md`.
>
> **Drift check (run first)**:
> `git diff --stat cdfb791..HEAD -- rust/lumina-transport/src/tls.rs rust/lumina-rdp/src/tls.rs rust/lumina-vnc/src/tls_stream.rs`
> If in-scope files drifted, re-read before editing.

## Status

- **Priority**: P0
- **Effort**: M
- **Risk**: MED (TLS handshakes can break if schemes/provider mismatch)
- **Depends on**: none
- **Category**: security
- **Planned at**: commit `cdfb791`, 2026-07-16

## Why this matters

QUIC client TLS uses a custom `TrustedCertVerifier` that correctly pins the expected certificate DER, but **`verify_tls12_signature` and `verify_tls13_signature` always return `Ok(HandshakeSignatureValid::assertion())`** without checking the signature. RDP and VNC already call `rustls::crypto::verify_tls1x_signature` with the ring provider algorithms. An attacker who can terminate TCP/QUIC and present the pinned cert bytes in a malformed way, or abuse missing signature checks depending on rustls version behavior, should not get a free pass relative to the other transports. Align QUIC with the proven RDP/VNC pattern.

## Current state

### Broken (QUIC)

`rust/lumina-transport/src/tls.rs` — `TrustedCertVerifier`:

```rust
fn verify_tls12_signature(...) -> Result<HandshakeSignatureValid, rustls::Error> {
    Ok(HandshakeSignatureValid::assertion())  // unconditional
}
fn verify_tls13_signature(...) -> Result<HandshakeSignatureValid, rustls::Error> {
    Ok(HandshakeSignatureValid::assertion())  // unconditional
}
fn supported_verify_schemes(&self) -> Vec<rustls::SignatureScheme> {
    vec![
        rustls::SignatureScheme::ECDSA_NISTP256_SHA256,
        rustls::SignatureScheme::ED25519,
        rustls::SignatureScheme::RSA_PSS_SHA256,
    ]
}
```

Cert pinning in `verify_server_cert` (exact DER equality) stays — that part is intentional for LAN self-signed hosts.

### Exemplar (RDP) — copy this pattern

`rust/lumina-rdp/src/tls.rs`:

```rust
use std::sync::LazyLock;
use rustls::crypto::{verify_tls12_signature, verify_tls13_signature, WebPkiSupportedAlgorithms};
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::{DigitallySignedStruct, Error, SignatureScheme};
// ...

static SIGNATURE_ALGS: LazyLock<WebPkiSupportedAlgorithms> = LazyLock::new(|| {
    rustls::crypto::ring::default_provider().signature_verification_algorithms
});

fn verify_tls12_signature(
    &self,
    message: &[u8],
    cert: &CertificateDer<'_>,
    dss: &DigitallySignedStruct,
) -> Result<HandshakeSignatureValid, Error> {
    rustls::crypto::verify_tls12_signature(message, cert, dss, &SIGNATURE_ALGS)
}

fn verify_tls13_signature(
    &self,
    message: &[u8],
    cert: &CertificateDer<'_>,
    dss: &DigitallySignedStruct,
) -> Result<HandshakeSignatureValid, Error> {
    rustls::crypto::verify_tls13_signature(message, cert, dss, &SIGNATURE_ALGS)
}

fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
    vec![
        SignatureScheme::RSA_PKCS1_SHA256,
        SignatureScheme::RSA_PKCS1_SHA384,
        SignatureScheme::RSA_PKCS1_SHA512,
        SignatureScheme::ECDSA_NISTP256_SHA256,
        SignatureScheme::ECDSA_NISTP384_SHA384,
        SignatureScheme::ED25519,
        SignatureScheme::RSA_PSS_SHA256,
        SignatureScheme::RSA_PSS_SHA384,
        SignatureScheme::RSA_PSS_SHA512,
    ]
}
```

VNC (`rust/lumina-vnc/src/tls_stream.rs`) uses the same `SIGNATURE_ALGS` + `verify_tls1x_signature` pattern.

### Workspace crypto

- `rust/Cargo.toml` workspace `rustls` uses `features = ["ring", "std"]`.
- Transport depends on `rustls = { workspace = true }`.

## Commands you will need

| Purpose | Command | Expected on success |
|---------|---------|---------------------|
| Transport tests | `cargo test -p lumina-transport --manifest-path rust/Cargo.toml` | exit 0 |
| Transport + handshake e2e | `cargo test -p lumina-transport --manifest-path rust/Cargo.toml --test e2e_handshake --test e2e_session` | exit 0 |
| Clippy | `cargo clippy -p lumina-transport --manifest-path rust/Cargo.toml -- -D warnings` | exit 0 |
| Optional full workspace tests | `cargo test --workspace --manifest-path rust/Cargo.toml` | exit 0 (if time allows) |

## Scope

**In scope**:

- `rust/lumina-transport/src/tls.rs`
- Tests in the same file under `#[cfg(test)]` **or** a small addition to `rust/lumina-transport/tests/` if unit-testing the verifier needs cert fixtures
- `advisor-plans/README.md` status row

**Out of scope**:

- Changing the pin model (exact DER / TOFU UX)
- RDP/VNC verifiers (already correct — do not “refactor for consistency” beyond copying the pattern)
- WebRTC DTLS
- Plan 001 relay auth

## Git workflow

- Branch: `advisor/002-quic-tls-signatures`
- Commit message example: `Verify QUIC TLS handshake signatures with ring provider`
- Do NOT push unless asked.

## Steps

### Step 1: Drift check

Confirm `TrustedCertVerifier` still has unconditional signature OK. Confirm RDP exemplar still uses `SIGNATURE_ALGS`.

**Verify**: `rg -n 'HandshakeSignatureValid::assertion|SIGNATURE_ALGS|verify_tls13_signature' rust/lumina-transport/src/tls.rs rust/lumina-rdp/src/tls.rs`

### Step 2: Port signature verification into transport TLS

In `rust/lumina-transport/src/tls.rs`:

1. Add the same imports/`LazyLock`/`SIGNATURE_ALGS` as RDP (adjust paths/names to match existing imports in the file).
2. Replace unconditional `Ok(assertion())` bodies with `rustls::crypto::verify_tls12_signature` / `verify_tls13_signature`.
3. Expand `supported_verify_schemes` to match RDP’s list (self-signed rcgen certs in this repo are typically ECDSA P-256 — keep ECDSA + ED25519 + RSA PSS/PKCS1 so peers don’t fail scheme negotiation).
4. Leave `verify_server_cert` DER pin logic unchanged.

**Verify**: `cargo test -p lumina-transport --manifest-path rust/Cargo.toml` → exit 0.

### Step 3: Ensure e2e handshake still works

**Verify**:

```bash
cargo test -p lumina-transport --manifest-path rust/Cargo.toml --test e2e_handshake --test e2e_session
cargo clippy -p lumina-transport --manifest-path rust/Cargo.toml -- -D warnings
```

→ exit 0.

### Step 4: Grep guard

**Verify**: `rg -n 'HandshakeSignatureValid::assertion' rust/lumina-transport/src/tls.rs` → **no matches** (or only inside comments).

### Step 5: Update index status to DONE.

## Test plan

- Prefer relying on existing e2e handshake/session tests (they perform real QUIC TLS with the self-signed identity helpers in this module).
- If you add a unit test, model after RDP’s `tofu_*` tests in `lumina-rdp/src/tls.rs` — but signature verification needs a real cert+key; e2e is enough if green.
- Do **not** add a test that only checks the function returns Ok with dummy bytes.

## Done criteria

- [ ] `verify_tls12_signature` / `verify_tls13_signature` delegate to rustls crypto + ring algs
- [ ] No unconditional `HandshakeSignatureValid::assertion()` in transport verifier
- [ ] `cargo test -p lumina-transport --manifest-path rust/Cargo.toml` exits 0
- [ ] e2e_handshake and e2e_session tests exit 0
- [ ] `cargo clippy -p lumina-transport --manifest-path rust/Cargo.toml -- -D warnings` exits 0
- [ ] Only in-scope files changed
- [ ] `advisor-plans/README.md` row DONE

## STOP conditions

- rustls API in the locked version differs and `verify_tls1x_signature` is unavailable — stop and report crate versions rather than inventing a custom verifier.
- e2e tests fail because rcgen certs use a scheme not in `supported_verify_schemes` — add the missing scheme from the RDP list; if still failing after matching RDP exactly, STOP.
- Drift shows transport already fixed — mark DONE / no-op.

## Maintenance notes

- Reviewers: compare side-by-side with `lumina-rdp/src/tls.rs` verifier.
- If rustls major-bumps, re-check `WebPkiSupportedAlgorithms` path.
- Do not reintroduce “dangerous accept all signatures” for performance.
