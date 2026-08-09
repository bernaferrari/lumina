package com.luminaflex.engine.security

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermission
import java.security.SecureRandom

/** Desktop key custody: random local key with owner-only permissions. */
internal actual object DeviceKey {
    private const val KEY_BYTES = 32

    private val key: ByteArray by lazy { loadOrCreateKey() }

    actual fun get(): ByteArray = key.copyOf()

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
}
