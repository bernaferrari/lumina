package com.luminaflex.domain.platform

import java.io.File

actual fun resolveConfigFilePath(): String {
    val home = System.getProperty("user.home") ?: "."
    return File(home, ".luminaflex/config.json").absolutePath
}
