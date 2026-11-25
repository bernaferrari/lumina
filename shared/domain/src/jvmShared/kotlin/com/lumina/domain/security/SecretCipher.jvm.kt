package com.lumina.domain.security

import com.lumina.domain.logging.LuminaLog
import java.nio.file.Files
import java.nio.file.Path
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
 * JVM/Android actual for [SecretCipher].
 *
 * New records are sealed by the Rust ChaCha20-Poly1305 backend that the engine
 * registers through [SecretCipherBackend] and carry `lfc2:chacha20:`.
 *
 * Without a registered backend, behaviour is explicit per platform
 * ([PlatformCredentialKey]):
 * - Desktop seals with the JVM AES-256-GCM fallback, tags the record
 *   `lfc2:aesgcm:` and logs every such seal. Its random 32-byte key lives in
 *   `~/.lumina/credential.key` (mode 0600 where POSIX permissions exist).
 * - Android fails closed with [CredentialCipherUnavailable]; the Rust cipher
 *   always ships there. Its key location is the app files directory and only
 *   serves reading older AES-GCM records.
 *
 * Untagged `lfc1:` records predate the tags and may come from either cipher:
 * the fallback key is tried first (only if its file exists), then Rust.
 */
@OptIn(ExperimentalEncodingApi::class)
internal actual object SecretCipher {
    private const val KEY_BYTES = 32
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private val secureRandom = SecureRandom()
    private val keyLock = Any()
    private var cachedKey: Pair<Path, SecretKeySpec>? = null

    /** Receives a line for every fallback seal; tests may capture it. */
    internal var fallbackNotice: (String) -> Unit = { message -> LuminaLog.warn("SecretCipher", message) }

    actual fun encrypt(plaintext: String): String {
        val backend = SecretCipherBackend.seal
        if (backend != null) {
            // A registered backend fault must be visible; never change cipher/key silently.
            return SECRET_CIPHER_RUST_PREFIX + Base64.encode(backend(plaintext.encodeToByteArray()))
        }
        if (!PlatformCredentialKey.sealsWithFallback) throw CredentialCipherUnavailable()
        val keyFile = PlatformCredentialKey.file() ?: throw CredentialCipherUnavailable()
        val sealed = sealWithKey(fallbackKey(keyFile, create = true)!!, plaintext)
        fallbackNotice(
            "Rust credential cipher is not registered; sealed with the JVM " +
                "AES-256-GCM fallback ($SECRET_CIPHER_PLATFORM_PREFIX) using $keyFile",
        )
        return sealed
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
            SECRET_CIPHER_RUST_PREFIX -> rustOpen(blob)
            SECRET_CIPHER_PLATFORM_PREFIX -> {
                val keyFile = PlatformCredentialKey.file() ?: throw CredentialCipherUnavailable()
                // No key file means the key is gone; the record can never authenticate.
                fallbackKey(keyFile, create = false)?.let { platformDecrypt(blob, it) }
            }
            // Read-only compatibility for old untagged records; authentication decides.
            else ->
                PlatformCredentialKey.file()
                    ?.let { fallbackKey(it, create = false) }
                    ?.let { platformDecrypt(blob, it) }
                    ?: rustOpen(blob)
        }
    }

    private fun rustOpen(blob: ByteArray): String? {
        val open = SecretCipherBackend.open ?: throw CredentialCipherUnavailable()
        return open(blob)?.decodeToString()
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

    /** The fallback key at [path]; created only for sealing, never for reading. */
    private fun fallbackKey(path: Path, create: Boolean): SecretKeySpec? = synchronized(keyLock) {
        cachedKey?.takeIf { it.first == path }?.let { return it.second }
        val loaded = loadKey(path) ?: if (create) createKey(path) else return null
        cachedKey = path to loaded
        loaded
    }

    private fun loadKey(path: Path): SecretKeySpec? {
        if (!Files.isRegularFile(path)) return null
        val bytes = Files.readAllBytes(path)
        if (bytes.size == KEY_BYTES) return SecretKeySpec(bytes, "AES")
        quarantineCorruptKey(path, bytes.size)
        return null
    }

    private fun createKey(path: Path): SecretKeySpec {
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
        LuminaLog.error(
            "SecretCipher",
            "Credential key at $path is malformed (size=$actualBytes, expected $KEY_BYTES bytes). " +
                (if (moved) "Renamed to $quarantined." else "Could not rename it aside.") +
                " A fresh key is generated on the next fallback seal; credentials sealed with the old key no longer decrypt.",
        )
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
