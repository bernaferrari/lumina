package com.lumina.engine.vnc

import com.lumina.engine.protocol.UnavailableProtocolOperation
import com.lumina.engine.quality.QualityLock

/** A complete frame and a draw callback must both confirm the viewport before input can use it. */
internal class VncPresentedViewport {
    private val lock = QualityLock()
    private var revision = 0uL
    private var awaitingChange = false
    private var firstFrameUs = 0L
    private var latestFrameUs = 0L
    private var presentedUs: Long? = null

    fun beginChange(): Boolean = lock.withLock {
        if (awaitingChange) return@withLock false
        awaitingChange = true
        true
    }

    fun rejectChange() = lock.withLock {
        awaitingChange = false
    }

    fun recordFrame(viewport: ULong, timestampUs: Long, onChange: () -> Unit) = lock.withLock {
        if (revision != viewport) {
            revision = viewport
            firstFrameUs = timestampUs
            presentedUs = null
            awaitingChange = false
            onChange()
        }
        latestFrameUs = timestampUs
    }

    fun notePresented(timestampUs: Long?) = lock.withLock {
        if (timestampUs == null) {
            presentedUs = null
        } else if (!awaitingChange && revision != 0uL && timestampUs in firstFrameUs..latestFrameUs) {
            presentedUs = timestampUs
        }
    }

    fun presentedTimestamp(): Long? = lock.withLock { presentedUs.takeUnless { awaitingChange } }

    fun send(timestampUs: Long?, write: (ULong) -> Unit) = lock.withLock {
        val presented = presentedUs
        if (awaitingChange || timestampUs == null || presented == null || timestampUs !in firstFrameUs..presented) {
            throw UnavailableProtocolOperation("Wait for the selected display to appear before sending input.")
        }
        write(revision)
    }
}
