package com.lumina.engine.audio

import com.lumina.engine.quality.QualityLock

/** A decoded Sunshine Opus packet ready for timestamp-aware playback. */
data class SunshineAudioPacket(val sequence: Int, val rtpTimestamp: Long, val sampleRate: Int, val channels: Int, val pcmS16le: ByteArray)

data class SunshineAudioBufferStats(val queuedPackets: Int, val queuedBytes: Int, val droppedPackets: Long, val deliveredPackets: Long)

/**
 * Small timestamp-paced queue for Sunshine audio.
 *
 * The native session already bounds encoded packets. This second boundary is
 * deliberately independent: decoded PCM is much larger, and a stalled
 * platform audio sink must not turn network jitter into unbounded memory or
 * latency. The first packet establishes a local monotonic clock; later RTP
 * timestamps are released only when their media time is due.
 */
class SunshineAudioJitterBuffer(
    private val maxPackets: Int = 32,
    private val maxBytes: Int = 256 * 1024,
    private val maxPacketBytes: Int = 48 * 1024,
    private val startupLatencyUs: Long = 20_000,
) {
    private data class Entry(val extendedTimestamp: Long, val packet: SunshineAudioPacket, val bytes: Int)

    private val queue = mutableListOf<Entry>()
    private var queuedBytes = 0
    private var clockRemoteTimestamp: Long? = null
    private var clockLocalUs: Long? = null
    private var lastDeliveredTimestamp: Long? = null
    private var latestRemoteTimestamp: Long? = null
    private var audioFormat: Pair<Int, Int>? = null
    private var droppedPackets = 0L
    private var deliveredPackets = 0L
    private val lock = QualityLock()

    init {
        require(maxPackets > 0)
        require(maxBytes > 0)
        require(maxPacketBytes > 0 && maxPacketBytes <= maxBytes)
        require(startupLatencyUs in 0..MAX_STARTUP_LATENCY_US)
    }

    fun offer(packet: SunshineAudioPacket): Boolean = lock.withLock {
        val bytes = packet.pcmS16le.size
        if (packet.sampleRate !in setOf(8_000, 12_000, 16_000, 24_000, 48_000) ||
            packet.channels !in 1..2 ||
            bytes <= 0 ||
            bytes > maxPacketBytes ||
            bytes % (packet.channels * 2) != 0
        ) {
            droppedPackets++
            return@withLock false
        }

        val format = packet.sampleRate to packet.channels
        if (audioFormat != null && audioFormat != format) {
            // A timestamp clock cannot safely span a renegotiated PCM format.
            // The session owner must reset the buffer after a format change.
            droppedPackets++
            return@withLock false
        }
        audioFormat = format

        val extendedTimestamp = extendRtpTimestamp(packet.rtpTimestamp)

        // RTP timestamps are the media identity here. Reject duplicate or
        // already-consumed packets; sequence numbers can legitimately wrap.
        if (queue.any { it.extendedTimestamp == extendedTimestamp } ||
            lastDeliveredTimestamp?.let { extendedTimestamp <= it } == true
        ) {
            droppedPackets++
            return@withLock false
        }

        // At capacity, a delayed packet must not displace fresher audio. This
        // applies at each eviction: a large packet may otherwise remove both
        // older and newer entries before discovering that it still cannot fit.
        var entriesToDrop = 0
        var retainedBytes = queuedBytes
        var retainedCount = queue.size
        for (entry in queue) {
            if (retainedCount < maxPackets && retainedBytes <= maxBytes - bytes) break
            if (entry.extendedTimestamp > extendedTimestamp) {
                droppedPackets++
                return@withLock false
            }
            entriesToDrop++
            retainedBytes -= entry.bytes
            retainedCount--
        }
        repeat(entriesToDrop) {
            val removed = queue.removeAt(0)
            queuedBytes -= removed.bytes
            droppedPackets++
        }
        if (queue.size >= maxPackets || queuedBytes > maxBytes - bytes) {
            droppedPackets++
            return@withLock false
        }

        queue += Entry(extendedTimestamp, packet, bytes)
        queue.sortBy { it.extendedTimestamp }
        queuedBytes += bytes
        true
    }

    /**
     * Release packets whose RTP media time is due at monotonic [nowUs].
     *
     * The first packet starts a local audio clock after [startupLatencyUs].
     * This is an explicit audio-clock alignment model, not a claim that RTP
     * audio and the separately presented video stream share a synchronized
     * host clock.
     */
    fun drain(nowUs: Long): List<SunshineAudioPacket> = lock.withLock {
        if (queue.isEmpty()) return@withLock emptyList()
        val localStart = clockLocalUs ?: (nowUs + startupLatencyUs).also { clockLocalUs = it }
        val remoteStart = clockRemoteTimestamp
            ?: queue.first().extendedTimestamp.also { clockRemoteTimestamp = it }
        if (nowUs < localStart) return@withLock emptyList()
        val elapsedUs = (nowUs - localStart).coerceAtLeast(0L)
        // Sunshine increments this wire timestamp in milliseconds, independently
        // of the PCM sample rate (stream.cpp: audio.timestamp += packetDuration).
        val dueRemoteTimestamp = remoteStart + elapsedUs / 1_000L
        val ready = mutableListOf<SunshineAudioPacket>()
        while (queue.firstOrNull()?.extendedTimestamp?.let { it <= dueRemoteTimestamp } == true) {
            val entry = queue.removeAt(0)
            queuedBytes -= entry.bytes
            ready += entry.packet
            deliveredPackets++
            lastDeliveredTimestamp = entry.extendedTimestamp
        }
        ready
    }

    fun reset() = lock.withLock {
        queue.clear()
        queuedBytes = 0
        clockRemoteTimestamp = null
        clockLocalUs = null
        lastDeliveredTimestamp = null
        latestRemoteTimestamp = null
        audioFormat = null
    }

    fun stats(): SunshineAudioBufferStats = lock.withLock {
        SunshineAudioBufferStats(
            queuedPackets = queue.size,
            queuedBytes = queuedBytes,
            droppedPackets = droppedPackets,
            deliveredPackets = deliveredPackets,
        )
    }

    private fun extendRtpTimestamp(rawTimestamp: Long): Long {
        val raw = rawTimestamp and RTP_TIMESTAMP_MASK
        val previous = latestRemoteTimestamp
        val extended = if (previous == null) {
            raw
        } else {
            val previousRaw = previous and RTP_TIMESTAMP_MASK
            val delta = ((raw - previousRaw + RTP_HALF_RANGE) and RTP_TIMESTAMP_MASK) - RTP_HALF_RANGE
            previous + delta
        }
        if (previous == null || extended > previous) latestRemoteTimestamp = extended
        return extended
    }

    private companion object {
        const val RTP_TIMESTAMP_MASK = 0xffff_ffffL
        const val RTP_HALF_RANGE = 0x8000_0000L
        const val MAX_STARTUP_LATENCY_US = 250_000L
    }
}
