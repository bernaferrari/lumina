package com.luminaflex.domain.config

import java.io.File

internal actual fun readBundledDefaultYaml(): String? {
    val fromEnv = System.getenv("LUMINA_CONFIG_DEFAULT_PATH")?.trim()?.takeIf { it.isNotEmpty() }
    val candidates =
        listOfNotNull(
            fromEnv,
            File(System.getProperty("user.dir") ?: ".", "config/default.yaml").absolutePath,
        ).map { File(it) }.distinct()
    for (file in candidates) {
        if (file.isFile) return runCatching { file.readText() }.getOrNull()
    }
    return null
}
