package com.luminaflex.ui.platform

import okio.FileSystem
import okio.Path
import okio.buffer

/** Okio helpers for staging uploads before QUIC file transfer. */
internal object LuminaOkio {
    fun ensureDirectory(path: Path): Result<Unit> = runCatching {
        FileSystem.SYSTEM.createDirectories(path)
    }

    fun writeBytes(destination: Path, bytes: ByteArray): Result<Unit> = runCatching {
        destination.parent?.let { parent ->
            FileSystem.SYSTEM.createDirectories(parent)
        }
        FileSystem.SYSTEM.write(destination) {
            write(bytes)
        }
    }

    fun sanitizeFileName(name: String): String =
        name.substringAfterLast('/')
            .substringAfterLast('\\')
            .ifBlank { "upload.bin" }
            .map { ch ->
                if (ch.isLetterOrDigit() || ch == '.' || ch == '-' || ch == '_') ch else '_'
            }
            .joinToString("")
}