package com.luminaflex.engine.security

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/** Desktop key custody: random local key with owner-only permissions. */
internal actual object DeviceKey {
    private const val KEY_BYTES = 32
    private const val PBKDF2_ROUNDS = 210_000

    private val key: ByteArray by lazy { loadOrCreateKey() }
    private val legacyKey: ByteArray by lazy { deriveLegacyKey() }

    actual fun get(): ByteArray = key.copyOf()

    actual fun decryptionKeys(): List<ByteArray> = listOf(get(), legacyKey.copyOf()).distinctBy { it.contentHashCode() }

    private fun loadOrCreateKey(): ByteArray {
        val path = keyPath()
        if (Files.isRegularFile(path)) {
            Files.readAllBytes(path).takeIf { it.size == KEY_BYTES }?.let { return it }
        }
        val fresh = ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes)
        Files.createDirectories(path.parent)
        val temporary = Files.createTempFile(path.parent, "credential-key-", ".tmp")
        Files.write(temporary, fresh)
        restrictOwnerOnly(temporary)
        Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        restrictOwnerOnly(path)
        return fresh
    }

    private fun keyPath(): Path {
        val home = System.getProperty("user.home").orEmpty().ifEmpty { "." }
        return Paths.get(home, ".luminaflex", "credential.key")
    }

    private fun restrictOwnerOnly(path: Path) {
        runCatching {
            Files.setPosixFilePermissions(
                path,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
        }
    }

    private fun deriveLegacyKey(): ByteArray {
        val fingerprint =
            buildString {
                append("luminaflex.engine.device-key/v1")
                append('|').append(System.getProperty("os.name").orEmpty())
                append('|').append(System.getProperty("os.arch").orEmpty())
                append('|').append(System.getProperty("user.name").orEmpty())
                append('|').append(System.getProperty("user.home").orEmpty())
            }
        val spec =
            PBEKeySpec(
                fingerprint.toCharArray(),
                "luminaflex.engine.device-key.salt.v1".toByteArray(),
                PBKDF2_ROUNDS,
                KEY_BYTES * 8,
            )
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }
}
