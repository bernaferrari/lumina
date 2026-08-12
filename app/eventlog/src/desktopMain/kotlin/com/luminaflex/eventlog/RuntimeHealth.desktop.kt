package com.luminaflex.eventlog

import java.io.File

actual fun resolveRuntimeHealthPath(): String {
    val home = System.getProperty("user.home") ?: "."
    return File(home, ".luminaflex/runtime-health.json").absolutePath
}

internal actual fun installRuntimeCrashHook(recorder: RuntimeHealthRecorder) {
    val previous = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
        recorder.recordCrash(throwable.javaClass.simpleName)
        previous?.uncaughtException(thread, throwable)
    }
}

internal actual class RuntimeHealthLock {
    private val monitor = Any()

    actual fun <T> withLock(block: () -> T): T = synchronized(monitor, block)
}
