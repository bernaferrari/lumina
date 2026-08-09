package com.luminaflex.engine.security

import com.luminaflex.domain.security.SecretCipherBackend

/**
 * Registers the Rust credential AEAD (`secret_seal` / `secret_open`) as the
 * preferred backend for the domain's [SecretCipherBackend], so sealed credential
 * blobs use the single audited ChaCha20-Poly1305 construction once the engine is
 * up. The domain's built-in platform AEAD remains the fallback for values sealed
 * before this runs (and during domain unit tests, which never start the engine).
 *
 * [seal] / [open] are the bridge's `(deviceKey, payload) -> bytes` entry points
 * — passed in (rather than taking the bridge directly) so the wiring is fully
 * testable without a live native library. `open` throws on an authentication
 * failure; we convert that to `null` here to honor the [SecretCipherBackend]
 * contract and let the domain fall back to platform crypto.
 *
 * Idempotent: safe to call on every bridge construction.
 */
internal fun bindSecretCipherBackend(
    seal: (deviceKey: ByteArray, plaintext: ByteArray) -> ByteArray,
    open: (deviceKey: ByteArray, ciphertext: ByteArray) -> ByteArray,
) {
    SecretCipherBackend.seal = { plaintext ->
        seal(DeviceKey.get(), plaintext)
    }
    SecretCipherBackend.open = { ciphertext ->
        DeviceKey
            .decryptionKeys()
            .firstNotNullOfOrNull { key -> runCatching { open(key, ciphertext) }.getOrNull() }
    }
}
