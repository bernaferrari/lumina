package com.lumina.engine.protocol

import com.lumina.engine.quality.QualityLock

/** A late background read cannot replace the result of a newer user command. */
internal class CompanionSnapshotCache {
    private val lock = QualityLock()
    private var generation = 0L
    private var nextSequence = 0L
    private var appliedSequence = 0L
    private var snapshot: DesktopCompanionSnapshot? = null
    private var pendingVideoEnabled: Boolean? = null

    data class Request(val generation: Long, val sequence: Long, val previous: DesktopCompanionSnapshot?)

    fun reset(generation: Long) = lock.withLock {
        this.generation = generation
        nextSequence = 0
        appliedSequence = 0
        snapshot = null
        pendingVideoEnabled = null
    }

    fun current(): DesktopCompanionSnapshot? = lock.withLock { snapshot }

    fun begin(generation: Long): Request = lock.withLock {
        requireGeneration(generation)
        Request(generation, ++nextSequence, snapshot)
    }

    fun complete(request: Request, response: DesktopCompanionSnapshot): DesktopCompanionSnapshot = lock.withLock {
        requireGeneration(request.generation)
        val restored = response.restoreCatalogFrom(request.previous)
        if (request.sequence >= appliedSequence) {
            appliedSequence = request.sequence
            snapshot = restored
            pendingVideoEnabled = null
        } else if (snapshot == null) {
            snapshot = pendingVideoEnabled?.let { restored.copy(videoEnabled = it) } ?: restored
            pendingVideoEnabled = null
        }
        requireNotNull(snapshot)
    }

    fun setVideoEnabled(request: Request, enabled: Boolean) = lock.withLock {
        requireGeneration(request.generation)
        if (request.sequence >= appliedSequence) {
            appliedSequence = request.sequence
            snapshot = snapshot?.copy(videoEnabled = enabled)
            if (snapshot == null) pendingVideoEnabled = enabled
        }
    }

    private fun requireGeneration(expected: Long) {
        if (expected != generation) throw UnavailableProtocolOperation("The session connection is unavailable.")
    }
}
