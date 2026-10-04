package com.lumina.ui.viewmodel

import platform.Foundation.NSRecursiveLock

internal actual class SessionFramePublicationLock actual constructor() {
    private val lock = NSRecursiveLock()

    actual fun <T> withLock(block: () -> T): T {
        lock.lock()
        return try {
            block()
        } finally {
            lock.unlock()
        }
    }
}
