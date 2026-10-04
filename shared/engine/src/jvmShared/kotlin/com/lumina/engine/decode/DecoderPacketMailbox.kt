package com.lumina.engine.decode

import com.lumina.engine.rust.RustVideoFrame
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One scheduled worker and a bounded, contiguous decoder reference chain. */
internal class DecoderPacketMailbox(private val surfaceRequired: Boolean) {
    internal class Work(val packet: EncodedVideoPacket, val epoch: Long, val chain: Long, waitForResult: Boolean) {
        private val claimed = AtomicBoolean(false)
        private val completion = if (waitForResult) CountDownLatch(1) else null

        @Volatile
        private var completed = false

        @Volatile
        private var result: RustVideoFrame? = null

        fun finish(frame: RustVideoFrame? = null) {
            if (claimed.compareAndSet(false, true)) {
                result = frame
                completed = true
                completion?.countDown()
            }
        }

        fun await(timeoutMs: Long): RustVideoFrame? {
            checkNotNull(completion).await(timeoutMs, TimeUnit.MILLISECONDS)
            return result
        }

        val isCompleted: Boolean get() = completed
    }

    internal data class Admission(val schedule: Boolean = false, val recover: Boolean = false, val work: Work? = null)
    internal data class Snapshot(val epoch: Long, val surface: Any?, val retired: Boolean, val work: Work?)

    private val lock = Any()
    private val waiting = ArrayDeque<Work>(CAPACITY)
    private var waitingBytes = 0L
    private var epoch = 1L
    private var chain = 0L
    private var width = 0
    private var height = 0
    private var surface: Any? = null
    private var bootstrap: EncodedVideoPacket? = null
    private var needsKeyframe = true
    private var retired = false
    private var workerScheduled = false
    private var observedEpoch = 0L

    val hasSurface: Boolean get() = synchronized(lock) { !retired && surface != null }
    val queuedPackets: Int get() = synchronized(lock) { waiting.size }

    fun offer(packet: EncodedVideoPacket): Admission = synchronized(lock) {
        if (retired) return@synchronized Admission()
        if (!valid(packet)) return@synchronized invalidateLocked()
        if (surfaceRequired && surface == null) {
            // No Handler closure retains each detached packet. A bootstrap may
            // provide an initial picture; attachment still needs a fresh chain.
            if (packet.keyframe) bootstrap = packet
            return@synchronized Admission(recover = !packet.keyframe)
        }
        if (width != packet.width || height != packet.height) {
            invalidateStateLocked()
            width = packet.width
            height = packet.height
        }
        if (packet.keyframe) {
            clearWaitingLocked()
            chain++
            needsKeyframe = false
        } else if (needsKeyframe) {
            return@synchronized Admission(schedule = scheduleLocked(), recover = true)
        }
        if (waiting.size == CAPACITY || waitingBytes + packet.payload.size > MAX_WAITING_BYTES) {
            return@synchronized invalidateLocked()
        }
        val work = Work(packet, epoch, chain, waitForResult = !surfaceRequired)
        waiting.addLast(work)
        waitingBytes += packet.payload.size
        Admission(schedule = scheduleLocked(), work = work)
    }

    fun attach(nextSurface: Any?): Admission = synchronized(lock) {
        if (retired || surface === nextSurface) return@synchronized Admission()
        val retained = if (nextSurface != null) bootstrap else null
        invalidateStateLocked()
        surface = nextSurface
        bootstrap = null
        if (retained != null) {
            width = retained.width
            height = retained.height
            chain++
            waiting.addLast(Work(retained, epoch, chain, waitForResult = false))
            waitingBytes = retained.payload.size.toLong()
            // Packets between the retained bootstrap and attachment were
            // discarded. Their dependent frames must wait for a new keyframe.
            needsKeyframe = true
        }
        Admission(schedule = scheduleLocked(), recover = nextSurface != null)
    }

    fun take(): Snapshot = synchronized(lock) {
        observedEpoch = epoch
        val work = waiting.pollFirst()
        if (work != null) waitingBytes -= work.packet.payload.size
        Snapshot(epoch, surface, retired, work)
    }

    fun isCurrent(expectedEpoch: Long, expectedSurface: Any?): Boolean = synchronized(lock) {
        !retired && epoch == expectedEpoch && surface === expectedSurface
    }

    fun publishIfCurrent(expectedEpoch: Long, expectedSurface: Any?, publish: () -> Unit) = synchronized(lock) {
        if (!retired && epoch == expectedEpoch && surface === expectedSurface) publish()
    }

    /** Retry an unavailable codec input without skipping an earlier reference. */
    fun retry(work: Work): Admission = synchronized(lock) {
        if (retired || work.epoch != epoch || work.chain != chain) {
            work.finish()
            return@synchronized Admission()
        }
        if (waiting.size == CAPACITY || waitingBytes + work.packet.payload.size > MAX_WAITING_BYTES) {
            work.finish()
            return@synchronized invalidateLocked()
        }
        waiting.addFirst(work)
        waitingBytes += work.packet.payload.size
        Admission()
    }

    fun invalidate(expectedEpoch: Long? = null): Admission = synchronized(lock) {
        if (retired || (expectedEpoch != null && expectedEpoch != epoch)) return@synchronized Admission()
        invalidateLocked()
    }

    fun invalidate(work: Work): Admission = synchronized(lock) {
        if (retired || work.epoch != epoch || work.chain != chain) return@synchronized Admission()
        invalidateLocked()
    }

    /** Called by the sole running worker before it returns to its dispatcher. */
    fun finishWake(continueDraining: Boolean): Boolean = synchronized(lock) {
        if (waiting.isNotEmpty() || observedEpoch != epoch || (continueDraining && !retired)) {
            true
        } else {
            workerScheduled = false
            false
        }
    }

    fun retire(): Admission = synchronized(lock) {
        if (retired) return@synchronized Admission()
        invalidateStateLocked()
        retired = true
        surface = null
        bootstrap = null
        Admission(schedule = scheduleLocked())
    }

    private fun invalidateLocked(): Admission {
        invalidateStateLocked()
        return Admission(schedule = scheduleLocked(), recover = !retired)
    }

    private fun invalidateStateLocked() {
        epoch++
        chain++
        clearWaitingLocked()
        bootstrap = null
        needsKeyframe = true
    }

    private fun clearWaitingLocked() {
        waiting.forEach { it.finish() }
        waiting.clear()
        waitingBytes = 0
    }

    private fun scheduleLocked(): Boolean {
        if (workerScheduled) return false
        workerScheduled = true
        return true
    }

    private fun valid(packet: EncodedVideoPacket): Boolean = packet.width in 1..8_192 &&
        packet.height in 1..8_192 &&
        packet.width.toLong() * packet.height <= MAX_PIXELS &&
        packet.payload.size in 1..MAX_PACKET_BYTES

    private companion object {
        const val CAPACITY = 4
        const val MAX_PACKET_BYTES = 8 * 1024 * 1024
        const val MAX_WAITING_BYTES = 16L * 1024 * 1024
        const val MAX_PIXELS = 32L * 1024 * 1024
    }
}
