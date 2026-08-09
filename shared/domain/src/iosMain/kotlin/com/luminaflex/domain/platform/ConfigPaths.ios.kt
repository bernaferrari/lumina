package com.luminaflex.domain.platform

import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSURL
import platform.Foundation.NSUserDomainMask

actual fun resolveConfigFilePath(): String {
    val urls =
        NSFileManager.defaultManager.URLsForDirectory(
            directory = NSDocumentDirectory,
            inDomains = NSUserDomainMask,
        )
    val base = (urls.firstOrNull() as? NSURL)?.path ?: return "lumina_config.json"
    return "$base/lumina_config.json"
}
