package com.luminaflex.engine.platform

import okio.FileSystem
import okio.Path.Companion.toPath

/** Ensures an absolute directory exists before Rust file-transfer paths are configured. */
internal fun ensureDirectory(path: String): String {
    val okioPath = path.toPath()
    runCatching { FileSystem.SYSTEM.createDirectories(okioPath) }
        .onFailure { error ->
            System.err.println("LuminaFlex: failed to create directory $path: $error")
        }
    return path
}
