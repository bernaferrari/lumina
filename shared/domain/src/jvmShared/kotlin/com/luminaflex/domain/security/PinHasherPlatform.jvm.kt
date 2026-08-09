package com.luminaflex.domain.security

import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

internal actual object PinHasherPlatform {
    private val secureRandom = SecureRandom()

    actual fun randomSalt(): ByteArray = ByteArray(16).also { secureRandom.nextBytes(it) }

    actual fun pbkdf2Sha256(password: ByteArray, salt: ByteArray, iterations: Int, keyLength: Int): ByteArray {
        val spec =
            PBEKeySpec(
                password.decodeToString().toCharArray(),
                salt,
                iterations,
                keyLength * 8,
            )
        return SecretKeyFactory
            .getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(spec)
            .encoded
    }
}
