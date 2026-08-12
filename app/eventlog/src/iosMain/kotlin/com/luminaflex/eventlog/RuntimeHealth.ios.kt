@file:OptIn(kotlin.experimental.ExperimentalNativeApi::class)

package com.luminaflex.eventlog

import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSLock
import platform.Foundation.NSURL
import platform.Foundation.NSUserDomainMask
import kotlin.native.getUnhandledExceptionHook
import kotlin.native.setUnhandledExceptionHook

actual fun resolveRuntimeHealthPath(): String {
    val urls = NSFileManager.defaultManager.URLsForDirectory(NSDocumentDirectory, NSUserDomainMask)
    val base = (urls.firstOrNull() as? NSURL)?.path ?: return "runtime-health.json"
    return "$base/runtime-health.json"
}

internal actual fun installRuntimeCrashHook(recorder: RuntimeHealthRecorder) {
    val previous = getUnhandledExceptionHook()
    setUnhandledExceptionHook { throwable ->
        recorder.recordCrash(throwable::class.simpleName ?: "Throwable")
        previous?.invoke(throwable)
    }
}

internal actual class RuntimeHealthLock {
    private val lock = NSLock()

    actual fun <T> withLock(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }
}
