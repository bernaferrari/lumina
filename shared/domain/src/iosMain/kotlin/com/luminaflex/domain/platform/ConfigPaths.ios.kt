package com.luminaflex.domain.platform

import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSUserDomainMask

actual fun resolveConfigFilePath(): String {
    val urls = NSFileManager.defaultManager.URLsForDirectory(
        directory = NSDocumentDirectory,
        inDomains = NSUserDomainMask,
    )
    val base = urls.firstOrNull()?.path ?: return "lumina_config.json"
    return "$base/lumina_config.json"
}