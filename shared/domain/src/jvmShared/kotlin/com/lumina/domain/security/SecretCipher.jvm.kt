package com.lumina.domain.security

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.security.SecureRandom
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * JVM/desktop actual for [SecretCipher].
 *
 * Uses AES-256-GCM. The primary key is a **random 32-byte** value stored under
 * the user config directory (`~/.lumina/credential.key`, mode 0600 when the
 * filesystem supports POSIX permissions). Copying the SQLDelight DB alone is
 * insufficient without that key file.
 *
 * When the engine registers a Rust AEAD via [SecretCipherBackend], that path is
 * preferred for seal/open (explicitly tagged `lfc2:chacha20:` envelopes).
 */
@OptIn(ExperimentalEncodingApi::class)
internal actual object SecretCipher {
    private const val KEY_BYTES = 32
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private val secureRandom = SecureRandom()
    private val key: SecretKeySpec by lazy { loadOrCreateKey() }

    actual fun encrypt(plaintext: String): String {
        val backend = SecretCipherBackend.seal
        if (backend != null) {
            // A registered backend fault must be visible; never change cipher/key silently.
            return SECRET_CIPHER_RUST_PREFIX + Base64.encode(backend(plaintext.encodeToByteArray()))
        }
        return sealWithKey(key, plaintext)
    }

    actual fun decrypt(ciphertext: String): String? {
        if (!isSealed(ciphertext)) return null
        val prefix = when {
            ciphertext.startsWith(SECRET_CIPHER_RUST_PREFIX) -> SECRET_CIPHER_RUST_PREFIX
            ciphertext.startsWith(SECRET_CIPHER_PLATFORM_PREFIX) -> SECRET_CIPHER_PLATFORM_PREFIX
            else -> SECRET_CIPHER_PREFIX
        }
        val blob = runCatching { Base64.decode(ciphertext.removePrefix(prefix)) }.getOrNull() ?: return null
        return when (prefix) {
            SECRET_CIPHER_RUST_PREFIX -> {
                val open = SecretCipherBackend.open ?: throw CredentialCipherUnavailable()
                open(blob)?.decodeToString()
            }
            SECRET_CIPHER_PLATFORM_PREFIX -> platformDecrypt(blob, key)
            // Read-only compatibility for old untagged records; authentication decides.
            else -> platformDecrypt(blob, key) ?: run {
                val open = SecretCipherBackend.open ?: throw CredentialCipherUnavailable()
                open(blob)?.decodeToString()
            }
        }
    }

    private fun sealWithKey(secret: SecretKeySpec, plaintext: String): String {
        val iv = ByteArray(IV_BYTES).also { secureRandom.nextBytes(it) }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secret, GCMParameterSpec(TAG_BITS, iv))
        val sealed = cipher.doFinal(plaintext.encodeToByteArray())
        return SECRET_CIPHER_PLATFORM_PREFIX + Base64.encode(iv + sealed)
    }

    private fun platformDecrypt(blob: ByteArray, secret: SecretKeySpec): String? {
        if (blob.size < IV_BYTES + TAG_BITS / 8) return null
        val iv = blob.copyOfRange(0, IV_BYTES)
        val sealed = blob.copyOfRange(IV_BYTES, blob.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(TAG_BITS, iv))
        return try {
            cipher.doFinal(sealed).decodeToString()
        } catch (_: BadPaddingException) {
            // A bad authentication tag is a corrupt credential; unavailable providers,
            // invalid keys and storage failures must propagate and preserve the config.
            null
        }
    }

    actual fun isSealed(value: String): Boolean = value.startsWith(SECRET_CIPHER_PREFIX) ||
        value.startsWith(SECRET_CIPHER_RUST_PREFIX) ||
        value.startsWith(SECRET_CIPHER_PLATFORM_PREFIX)

    private fun loadOrCreateKey(): SecretKeySpec {
        val path = credentialKeyPath()
        if (Files.isRegularFile(path)) {
            val bytes = Files.readAllBytes(path)
            if (bytes.size == KEY_BYTES) {
                return SecretKeySpec(bytes, "AES")
            }
            quarantineCorruptKey(path, bytes.size)
        }
        val fresh = ByteArray(KEY_BYTES).also { secureRandom.nextBytes(it) }
        Files.createDirectories(path.parent)
        val temporary = Files.createTempFile(path.parent, "credential-key-", ".tmp")
        Files.write(temporary, fresh)
        restrictOwnerOnly(temporary)
        Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        restrictOwnerOnly(path)
        return SecretKeySpec(fresh, "AES")
    }

    /**
     * Never silently overwrite a malformed key file: move it aside first so the old
     * ciphertext stays recoverable for manual re-sealing, then surface the loss loudly.
     */
    private fun quarantineCorruptKey(path: Path, actualBytes: Int) {
        val quarantined = path.resolveSibling("${path.fileName}.corrupt-${System.currentTimeMillis()}")
        val moved = runCatching { Files.move(path, quarantined) }.isSuccess
        println(
            "ERROR [SecretCipher] Credential key at $path is malformed (size=$actualBytes, expected " +
                "$KEY_BYTES bytes). " +
                (if (moved) "Renamed to $quarantined." else "Could not rename it aside.") +
                " Generating a fresh key; previously sealed credentials will no longer decrypt.",
        )
    }

    private fun credentialKeyPath(): Path {
        val home = System.getProperty("user.home").orEmpty().ifEmpty { "." }
        return Paths.get(home, ".lumina", "credential.key")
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
}
