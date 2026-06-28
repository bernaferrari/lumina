package com.luminaflex.domain.security

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * JVM/desktop actual for [SecretCipher].
 *
 * Uses AES-256-GCM (encrypt-then-MAC, built in). The key is derived once via
 * PBKDF2-HMAC-SHA256 from a machine-bound fingerprint (OS + account + home dir)
 * combined with a fixed app pepper/salt. This is the deliberately
 * "deterministic-but-keyed" fallback: it round-trips on the same machine, never
 * ships plaintext (the output is always GCM ciphertext), and is far stronger than
 * plain Base64. On Android a stronger Keystore-backed key could replace this; the
 * shared JVM source keeps both targets compiling and the desktop test target green.
 */
@OptIn(ExperimentalEncodingApi::class)
internal actual object SecretCipher {
    private const val KEY_BITS = 256
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private val secureRandom = SecureRandom()
    private val key: SecretKeySpec by lazy { deriveKey() }

    actual fun encrypt(plaintext: String): String {
        // Prefer the Rust AEAD when the engine has registered it; fall back to the
        // built-in AES-GCM (the default that keeps the domain self-contained and
        // tested when the engine is absent).
        val backend = SecretCipherBackend.seal
        if (backend != null) {
            val sealed = runCatching { backend(plaintext.encodeToByteArray()) }.getOrNull()
            if (sealed != null) return SECRET_CIPHER_PREFIX + Base64.encode(sealed)
        }
        val iv = ByteArray(IV_BYTES).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        // AES-GCM appends the authentication tag to the ciphertext.
        val sealed = cipher.doFinal(plaintext.encodeToByteArray())
        return SECRET_CIPHER_PREFIX + Base64.encode(iv + sealed)
    }

    actual fun decrypt(ciphertext: String): String? {
        if (!isSealed(ciphertext)) return null
        val blob = runCatching { Base64.decode(ciphertext.removePrefix(SECRET_CIPHER_PREFIX)) }
            .getOrNull() ?: return null
        // Prefer the Rust AEAD; if it declines (null) or faults, fall back to the
        // built-in AES-GCM so values sealed before the engine was up still open.
        val backend = SecretCipherBackend.open
        if (backend != null) {
            runCatching { backend(blob) }.getOrNull()?.let { return it.decodeToString() }
        }
        return platformDecrypt(blob)
    }

    private fun platformDecrypt(blob: ByteArray): String? = runCatching {
        if (blob.size <= IV_BYTES) return null
        val iv = blob.copyOfRange(0, IV_BYTES)
        val sealed = blob.copyOfRange(IV_BYTES, blob.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.doFinal(sealed).decodeToString()
    }.getOrNull()

    actual fun isSealed(value: String): Boolean = value.startsWith(SECRET_CIPHER_PREFIX)

    private fun deriveKey(): SecretKeySpec {
        val fingerprint = buildString {
            append("luminaflex-credential-key/v1")
            append('|').append(System.getProperty("os.name").orEmpty())
            append('|').append(System.getProperty("os.arch").orEmpty())
            append('|').append(System.getProperty("user.name").orEmpty())
            append('|').append(System.getProperty("user.home").orEmpty())
        }
        // Fixed app-bound salt + pepper; the machine fingerprint is the secret.
        val salt = "luminaflex.secret.salt.v1".encodeToByteArray()
        val spec = PBEKeySpec(fingerprint.toCharArray(), salt, 210_000, KEY_BITS)
        val derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(derived, "AES")
    }
}
