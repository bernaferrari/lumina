package com.luminaflex.ui.viewmodel.session

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** User actions wait their turn; periodic snapshots never build a backlog. */
internal class CompanionRequestGate {
    private val mutex = Mutex()

    suspend fun refresh(block: suspend () -> Unit) {
        if (!mutex.tryLock()) return
        try {
            block()
        } finally {
            mutex.unlock()
        }
    }

    suspend fun action(block: suspend () -> Unit) = mutex.withLock { block() }
}
