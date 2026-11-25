package com.lumina.engine.platform

import com.lumina.domain.logging.LuminaLog
import okio.FileSystem
import okio.Path.Companion.toPath

/** Ensures an absolute directory exists before Rust file-transfer paths are configured. */
internal fun ensureDirectory(path: String): String {
    val okioPath = path.toPath()
    runCatching { FileSystem.SYSTEM.createDirectories(okioPath) }
        .onFailure { error ->
            LuminaLog.warn("LuminaOkioPaths", "Failed to create directory $path", error)
        }
    return path
}
