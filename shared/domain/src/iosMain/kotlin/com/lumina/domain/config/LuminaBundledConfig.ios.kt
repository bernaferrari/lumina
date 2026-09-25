package com.lumina.domain.config

import kotlinx.cinterop.ExperimentalForeignApi
import okio.FileSystem
import okio.Path.Companion.toPath
import platform.Foundation.NSBundle

@OptIn(ExperimentalForeignApi::class)
internal actual fun readBundledDefaultYaml(): String? {
    // Packaged builds ship config/default.yaml as a bundle resource; simulator/debug
    // runs fall back to the repo checkout next to the .app bundle.
    val candidates =
        listOfNotNull(
            NSBundle.mainBundle.pathForResource("default", "yaml"),
            NSBundle.mainBundle.bundlePath + "/../../../config/default.yaml",
        )
    return candidates
        .firstOrNull { FileSystem.SYSTEM.exists(it.toPath()) }
        ?.let { path ->
            runCatching {
                FileSystem.SYSTEM.read(path.toPath()) { readUtf8() }
            }.getOrNull()
        }
}
