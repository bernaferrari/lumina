package com.lumina.eventlog

import java.io.File

actual fun resolveInteractionLogPath(): String {
    val cwd = System.getProperty("user.dir") ?: "."
    val projectLog = File(cwd, "app/eventlog/logs/interaction-events.jsonl")
    projectLog.parentFile?.mkdirs()
    if (projectLog.parentFile?.exists() == true) {
        return projectLog.absolutePath
    }
    val home = System.getProperty("user.home") ?: "."
    return File(home, ".lumina/interaction-events.jsonl").absolutePath
}
