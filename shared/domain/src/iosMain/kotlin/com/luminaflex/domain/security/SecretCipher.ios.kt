package com.luminaflex.domain.security

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** iOS credential encryption is owned by the engine's Keychain-backed Rust AEAD. */
@OptIn(ExperimentalEncodingApi::class)
internal actual object SecretCipher {
    actual fun encrypt(plaintext: String): String {
        val seal = checkNotNull(SecretCipherBackend.seal) { "Credential cipher backend is unavailable" }
        return SECRET_CIPHER_PREFIX + Base64.encode(seal(plaintext.encodeToByteArray()))
    }

    actual fun decrypt(ciphertext: String): String? {
        if (!isSealed(ciphertext)) return null
        val open = SecretCipherBackend.open ?: return null
        val blob =
            runCatching { Base64.decode(ciphertext.removePrefix(SECRET_CIPHER_PREFIX)) }
                .getOrNull() ?: return null
        return runCatching { open(blob)?.decodeToString() }.getOrNull()
    }

    actual fun isSealed(value: String): Boolean = value.startsWith(SECRET_CIPHER_PREFIX)
}
