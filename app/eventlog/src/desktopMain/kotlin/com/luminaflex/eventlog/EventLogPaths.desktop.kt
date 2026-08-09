package com.luminaflex.eventlog

import java.io.File

actual fun resolveInteractionLogPath(): String {
    val cwd = System.getProperty("user.dir") ?: "."
    val projectLog = File(cwd, "app/eventlog/logs/interaction-events.jsonl")
    projectLog.parentFile?.mkdirs()
    if (projectLog.parentFile?.exists() == true) {
        return projectLog.absolutePath
    }
    val home = System.getProperty("user.home") ?: "."
    return File(home, ".luminaflex/interaction-events.jsonl").absolutePath
}
