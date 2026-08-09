package com.luminaflex.domain.platform

import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermission

/**
 * JVM/desktop/android actual: chmod the config file to `rw-------` (0600) on POSIX
 * file systems. On non-POSIX stores (e.g. Windows) POSIX permissions cannot be set,
 * so we fall back to best-effort owner-only access via [java.io.File].
 */
internal actual fun restrictConfigFilePermissions(absolutePath: String) {
    runCatching {
        val path = Paths.get(absolutePath)
        val view = Files.getFileAttributeView(path, PosixFileAttributeView::class.java)
        if (view != null) {
            view.setPermissions(
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                ),
            )
        } else {
            val file = path.toFile()
            file.setReadable(false, false)
            file.setReadable(true, true)
            file.setWritable(false, false)
            file.setWritable(true, true)
            file.setExecutable(false, false)
        }
    }
}
