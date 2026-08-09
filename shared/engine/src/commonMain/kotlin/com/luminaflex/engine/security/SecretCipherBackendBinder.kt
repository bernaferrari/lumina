package com.luminaflex.engine.security

import com.luminaflex.domain.security.SecretCipherBackend

/**
 * Registers the Rust credential AEAD (`secret_seal` / `secret_open`) as the
 * backend for the domain's [SecretCipherBackend], so sealed credential blobs use
 * the audited ChaCha20-Poly1305 construction once the engine is up.
 *
 * [seal] / [open] are the bridge's `(deviceKey, payload) -> bytes` entry points
 * — passed in (rather than taking the bridge directly) so the wiring is fully
 * testable without a live native library. `open` throws on an authentication
 * failure; we convert that to `null` here to honor the [SecretCipherBackend]
 * contract.
 *
 * Idempotent: safe to call on every bridge construction.
 */
internal fun bindSecretCipherBackend(
    seal: (deviceKey: ByteArray, plaintext: ByteArray) -> ByteArray,
    open: (deviceKey: ByteArray, ciphertext: ByteArray) -> ByteArray,
    keyProvider: () -> ByteArray = DeviceKey::get,
) {
    SecretCipherBackend.seal = { plaintext ->
        seal(keyProvider(), plaintext)
    }
    SecretCipherBackend.open = { ciphertext ->
        runCatching { open(keyProvider(), ciphertext) }.getOrNull()
    }
}
