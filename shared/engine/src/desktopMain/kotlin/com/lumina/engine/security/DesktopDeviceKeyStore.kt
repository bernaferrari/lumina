package com.lumina.engine.security

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom

private const val DESKTOP_KEY_BYTES = 32
private const val KEY_UNAVAILABLE =
    "Couldn't open Lumina's saved connection key. Restore its original backup and reopen Lumina. " +
        "No existing key was replaced."

/** Disk seam used by desktop custody; callers supply only their app-owned key location. */
internal fun loadOrCreateDesktopDeviceKey(
    path: Path,
    newKey: () -> ByteArray = { ByteArray(DESKTOP_KEY_BYTES).also(SecureRandom()::nextBytes) },
): ByteArray = try {
    val existing = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }
    if (existing != null) {
        readExistingDesktopKey(path, existing)
    } else {
        createDesktopKey(path, newKey)
    }
} catch (failure: IOException) {
    throw IOException(KEY_UNAVAILABLE, failure)
}

private fun createDesktopKey(path: Path, newKey: () -> ByteArray): ByteArray {
    Files.createDirectories(path.parent)
    val fresh = newKey()
    try {
        if (fresh.size != DESKTOP_KEY_BYTES) throw IOException("Invalid new connection key")
        val ownerOnly = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        val attributes: Array<FileAttribute<*>> =
            if (Files.getFileAttributeView(path.parent, PosixFileAttributeView::class.java) != null) {
                arrayOf(PosixFilePermissions.asFileAttribute(ownerOnly))
            } else {
                // Preserve the current non-POSIX provider behavior; no Windows ACL/reset migration.
                emptyArray()
            }
        val options: Set<OpenOption> = setOf(
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
            LinkOption.NOFOLLOW_LINKS,
        )
        try {
            FileChannel.open(path, options, *attributes).use { writer ->
                val buffer = ByteBuffer.wrap(fresh)
                while (buffer.hasRemaining()) writer.write(buffer)
                writer.force(true)
            }
        } catch (_: FileAlreadyExistsException) {
            // Another genuine creator owns that node. Never rename/replace it.
            return readExistingDesktopKey(path)
        }
        // CREATE_NEW publishes an exclusive leaf, not an atomic complete key. A crash or
        // failed write can leave a partial node; future opens preserve it and fail closed.
        val installed = readExistingDesktopKey(path)
        if (!installed.contentEquals(fresh)) throw IOException("Connection key changed during creation")
        return installed
    } finally {
        fresh.fill(0)
    }
}

private fun readExistingDesktopKey(
    path: Path,
    before: BasicFileAttributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS),
): ByteArray {
    if (!before.isRegularFile || before.size() != DESKTOP_KEY_BYTES.toLong()) {
        throw IOException("Existing connection key is unavailable")
    }
    val bytes = ByteArray(DESKTOP_KEY_BYTES)
    try {
        FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { reader ->
            if (reader.size() != DESKTOP_KEY_BYTES.toLong()) throw IOException("Existing connection key changed")
            val buffer = ByteBuffer.wrap(bytes)
            while (buffer.hasRemaining()) {
                if (reader.read(buffer) < 0) throw IOException("Existing connection key is incomplete")
            }
            if (reader.read(ByteBuffer.allocate(1)) != -1 || reader.size() != DESKTOP_KEY_BYTES.toLong()) {
                throw IOException("Existing connection key changed")
            }
        }
        val after = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!after.isRegularFile ||
            after.size() != before.size() ||
            (before.fileKey() != null && before.fileKey() != after.fileKey()) ||
            before.lastModifiedTime() != after.lastModifiedTime()
        ) {
            throw IOException("Existing connection key changed")
        }
        return bytes
    } catch (failure: Throwable) {
        bytes.fill(0)
        throw failure
    }
}
