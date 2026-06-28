package com.luminaflex.engine.security

import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * JVM (desktop + Android) actual: derives a stable 32-byte key from a
 * machine-bound fingerprint via PBKDF2-HMAC-SHA256. Mirrors the domain fallback
 * AEAD's keying so the same machine yields the same key across launches without
 * persisting anything. The salt/label are distinct so this key is independent of
 * the domain's platform-fallback key.
 */
internal actual object DeviceKey {
    private const val KEY_BITS = 256
    private const val PBKDF2_ROUNDS = 210_000

    private val key: ByteArray by lazy { derive() }

    actual fun get(): ByteArray = key

    private fun derive(): ByteArray {
        val fingerprint = buildString {
            append("luminaflex.engine.device-key/v1")
            append('|').append(System.getProperty("os.name").orEmpty())
            append('|').append(System.getProperty("os.arch").orEmpty())
            append('|').append(System.getProperty("user.name").orEmpty())
            append('|').append(System.getProperty("user.home").orEmpty())
        }
        val salt = "luminaflex.engine.device-key.salt.v1".encodeToByteArray()
        val spec = PBEKeySpec(fingerprint.toCharArray(), salt, PBKDF2_ROUNDS, KEY_BITS)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec)
                .encoded
        } finally {
            spec.clearPassword()
        }
    }
}
