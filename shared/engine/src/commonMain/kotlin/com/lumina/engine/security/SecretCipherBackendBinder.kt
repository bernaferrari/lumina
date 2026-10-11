package com.lumina.engine.security

import com.lumina.domain.security.SecretCipherBackend
import com.lumina.engine.rust.FfiException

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
        // Storage/key-custody failures and native linkage errors remain retryable.
        val key = keyProvider()
        try {
            open(key, ciphertext)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: FfiException) {
            if (error.code == "Crypto") null else throw error
        }
    }
}
