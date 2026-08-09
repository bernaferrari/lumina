package com.luminaflex.eventlog

import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSURL
import platform.Foundation.NSUserDomainMask

actual fun resolveInteractionLogPath(): String {
    val urls =
        NSFileManager.defaultManager.URLsForDirectory(
            directory = NSDocumentDirectory,
            inDomains = NSUserDomainMask,
        )
    val base = (urls.firstOrNull() as? NSURL)?.path ?: return "interaction-events.jsonl"
    return "$base/interaction-events.jsonl"
}
