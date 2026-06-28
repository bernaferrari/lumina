package com.luminaflex.domain.security

/**
 * Engine-integration seam for [SecretCipher]: an optional Rust AEAD
 * (ChaCha20-Poly1305) that the engine pushes in once its native bridge is ready,
 * so credential blobs are sealed/opened by a single audited construction instead
 * of duplicated per-platform crypto. Domain stays self-contained — it never
 * depends on the engine; the engine *registers* its AEAD here at startup.
 *
 * This deliberately bypasses dependency injection: Koin strict mode forbids an
 * engine module from binding a domain-owned interface, so a plain callback
 * registration is the clean seam. When both callbacks are `null` (domain unit
 * tests, or before the engine initializes), [SecretCipher] uses its built-in
 * platform AEAD — the default that always works.
 *
 * Contract — engine-side registrars MUST honor this:
 * - [seal] takes plaintext bytes and returns `nonce(12) || ciphertext + tag(16)`.
 *   It may throw on a hard backend fault; [SecretCipher.encrypt] tolerates that
 *   by falling back to the platform AEAD.
 * - [open] reverses [seal] and MUST return `null` (never throw) on a truncated
 *   blob, a key/algorithm mismatch, or any authentication failure. Returning
 *   `null` is what lets [SecretCipher.decrypt] transparently fall back to the
 *   platform AEAD for values sealed before the engine was available — so a stale
 *   or mis-keyed Rust backend can never lock a user out of their credentials.
 */
public object SecretCipherBackend {
    /** Plaintext → `nonce(12) || ciphertext + tag(16)`, or throws on a hard fault. */
    public var seal: ((ByteArray) -> ByteArray)? = null

    /** `nonce(12) || ciphertext + tag(16)` → plaintext, or `null` on any failure. */
    public var open: ((ByteArray) -> ByteArray?)? = null
}
