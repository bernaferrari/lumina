package com.lumina.domain.security

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** iOS credential encryption is owned by the engine's Keychain-backed Rust AEAD. */
@OptIn(ExperimentalEncodingApi::class)
internal actual object SecretCipher {
    actual fun encrypt(plaintext: String): String {
        val seal = checkNotNull(SecretCipherBackend.seal) { "Credential cipher backend is unavailable" }
        return SECRET_CIPHER_RUST_PREFIX + Base64.encode(seal(plaintext.encodeToByteArray()))
    }

    actual fun decrypt(ciphertext: String): String? {
        if (!isSealed(ciphertext)) return null
        val open = SecretCipherBackend.open ?: throw CredentialCipherUnavailable()
        val blob =
            runCatching { Base64.decode(ciphertext.removePrefix(SECRET_CIPHER_RUST_PREFIX).removePrefix(SECRET_CIPHER_PREFIX)) }
                .getOrNull() ?: return null
        return open(blob)?.decodeToString()
    }

    actual fun isSealed(value: String): Boolean = value.startsWith(SECRET_CIPHER_PREFIX) || value.startsWith(SECRET_CIPHER_RUST_PREFIX)
}
