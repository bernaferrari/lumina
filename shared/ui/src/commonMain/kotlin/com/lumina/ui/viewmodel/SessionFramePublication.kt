package com.lumina.ui.viewmodel

/**
 * Cancelling a collector cannot recall a frame callback already writing a recording.
 * Each observation owns a lease; retirement and its final picture publication are
 * serialized here. Only short, in-memory sink updates belong inside this boundary.
 */
internal class SessionFramePublication {
    private val lock = SessionFramePublicationLock()
    private var generation = 0L

    fun begin(): Lease = lock.withLock {
        Lease(++generation)
    }

    fun retire(clearPicture: () -> Unit = {}) = lock.withLock {
        generation++
        clearPicture()
    }

    inner class Lease internal constructor(private val ownerGeneration: Long) {
        val isCurrent: Boolean
            get() = lock.withLock { ownerGeneration == generation }

        fun publish(updatePicture: () -> Unit): Boolean = lock.withLock {
            if (ownerGeneration != generation) return@withLock false
            updatePicture()
            true
        }
    }
}

internal expect class SessionFramePublicationLock() {
    fun <T> withLock(block: () -> T): T
}
