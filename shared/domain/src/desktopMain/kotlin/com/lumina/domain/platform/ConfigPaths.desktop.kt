package com.lumina.domain.platform

import java.io.File

actual fun resolveConfigFilePath(): String {
    val home = System.getProperty("user.home") ?: "."
    return File(home, ".lumina/config.json").absolutePath
}
