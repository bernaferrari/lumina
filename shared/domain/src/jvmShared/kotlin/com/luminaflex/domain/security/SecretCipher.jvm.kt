package com.luminaflex.domain.security

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermission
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
 * Uses AES-256-GCM. The primary key is a **random 32-byte** value stored under
 * the user config directory (`~/.luminaflex/credential.key`, mode 0600 when the
 * filesystem supports POSIX permissions). Copying the SQLDelight DB alone is
 * insufficient without that key file.
 *
 * Legacy blobs sealed with the old PBKDF2-from-machine-fingerprint key still
 * decrypt; callers that rewrite on read (CredentialVault / config secrets)
 * gradually re-seal under the random key.
 *
 * When the engine registers a Rust AEAD via [SecretCipherBackend], that path is
 * preferred for seal/open (same `lfc1:` prefix contract).
 */
@OptIn(ExperimentalEncodingApi::class)
internal actual object SecretCipher {
    private const val KEY_BITS = 256
    private const val KEY_BYTES = 32
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private val secureRandom = SecureRandom()
    private val key: SecretKeySpec by lazy { loadOrCreateKey() }
    private val legacyKey: SecretKeySpec by lazy { deriveLegacyPbkdf2Key() }

    actual fun encrypt(plaintext: String): String {
        val backend = SecretCipherBackend.seal
        if (backend != null) {
            val sealed = runCatching { backend(plaintext.encodeToByteArray()) }.getOrNull()
            if (sealed != null) return SECRET_CIPHER_PREFIX + Base64.encode(sealed)
        }
        return sealWithKey(key, plaintext)
    }

    actual fun decrypt(ciphertext: String): String? {
        if (!isSealed(ciphertext)) return null
        val blob =
            runCatching { Base64.decode(ciphertext.removePrefix(SECRET_CIPHER_PREFIX)) }
                .getOrNull() ?: return null
        val backend = SecretCipherBackend.open
        if (backend != null) {
            runCatching { backend(blob) }.getOrNull()?.let { return it.decodeToString() }
        }
        // Prefer the random local key; fall back to legacy PBKDF2 for migration.
        platformDecrypt(blob, key)?.let { return it }
        return platformDecrypt(blob, legacyKey)
    }

    private fun sealWithKey(secret: SecretKeySpec, plaintext: String): String {
        val iv = ByteArray(IV_BYTES).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secret, GCMParameterSpec(TAG_BITS, iv))
        val sealed = cipher.doFinal(plaintext.encodeToByteArray())
        return SECRET_CIPHER_PREFIX + Base64.encode(iv + sealed)
    }

    private fun platformDecrypt(blob: ByteArray, secret: SecretKeySpec): String? = runCatching {
        if (blob.size <= IV_BYTES) return null
        val iv = blob.copyOfRange(0, IV_BYTES)
        val sealed = blob.copyOfRange(IV_BYTES, blob.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(TAG_BITS, iv))
        cipher.doFinal(sealed).decodeToString()
    }.getOrNull()

    actual fun isSealed(value: String): Boolean = value.startsWith(SECRET_CIPHER_PREFIX)

    private fun loadOrCreateKey(): SecretKeySpec {
        val path = credentialKeyPath()
        return try {
            if (Files.isRegularFile(path)) {
                val bytes = Files.readAllBytes(path)
                if (bytes.size == KEY_BYTES) {
                    return SecretKeySpec(bytes, "AES")
                }
            }
            val fresh = ByteArray(KEY_BYTES).also { secureRandom.nextBytes(it) }
            Files.createDirectories(path.parent)
            Files.write(path, fresh)
            restrictOwnerOnly(path)
            SecretKeySpec(fresh, "AES")
        } catch (_: Exception) {
            // Headless CI / read-only home: fall back to legacy deterministic key
            // so unit tests and degraded environments still round-trip.
            deriveLegacyPbkdf2Key()
        }
    }

    private fun credentialKeyPath(): Path {
        val home = System.getProperty("user.home").orEmpty().ifEmpty { "." }
        return Paths.get(home, ".luminaflex", "credential.key")
    }

    private fun restrictOwnerOnly(path: Path) {
        runCatching {
            val perms =
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                )
            Files.setPosixFilePermissions(path, perms)
        }
    }

    /**
     * Pre-2026-07 key derivation (PBKDF2 over OS/user/home fingerprint). Kept
     * solely so existing sealed blobs still open after the random-key upgrade.
     */
    private fun deriveLegacyPbkdf2Key(): SecretKeySpec {
        val fingerprint =
            buildString {
                append("luminaflex-credential-key/v1")
                append('|').append(System.getProperty("os.name").orEmpty())
                append('|').append(System.getProperty("os.arch").orEmpty())
                append('|').append(System.getProperty("user.name").orEmpty())
                append('|').append(System.getProperty("user.home").orEmpty())
            }
        val salt = "luminaflex.secret.salt.v1".encodeToByteArray()
        val spec = PBEKeySpec(fingerprint.toCharArray(), salt, 210_000, KEY_BITS)
        val derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        spec.clearPassword()
        return SecretKeySpec(derived, "AES")
    }
}
