package com.lumina.domain.platform

import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSURL
import platform.Foundation.NSUserDomainMask

// No legacy `.luminaflex` migration exists on iOS: this path is a fixed
// app-sandbox file (`Documents/lumina_config.json`) whose name the
// LuminaFlex → Lumina rename never changed, and the bundle-id change
// (com.luminaflex.ios → com.lumina.ios) means old installs are separate apps
// with fresh sandboxes. Desktop is the only platform whose on-disk layout
// moved (see LegacyConfigDirMigration in desktopMain).
actual fun resolveConfigFilePath(): String {
    val urls =
        NSFileManager.defaultManager.URLsForDirectory(
            directory = NSDocumentDirectory,
            inDomains = NSUserDomainMask,
        )
    val base = (urls.firstOrNull() as? NSURL)?.path ?: return "lumina_config.json"
    return "$base/lumina_config.json"
}
