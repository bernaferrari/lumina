package com.luminaflex.engine.quality

internal actual class QualityLock actual constructor() {
    actual fun <T> withLock(block: () -> T): T = synchronized(this, block)
}
