package com.lumina.ui.viewmodel

internal actual class SessionFramePublicationLock actual constructor() {
    actual fun <T> withLock(block: () -> T): T = synchronized(this, block)
}
