package com.lumina.engine.platform

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

internal fun privateFolderReceiveCache(parent: Path): String {
    val path = parent.resolve("lumina-folder-receipts")
    try {
        Files.createDirectory(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
    } catch (_: java.nio.file.FileAlreadyExistsException) {
        // Native held-root validation rejects a foreign, linked or shared existing leaf.
    }
    check(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) { "Private receive cache is unavailable" }
    return path.toAbsolutePath().toString()
}
