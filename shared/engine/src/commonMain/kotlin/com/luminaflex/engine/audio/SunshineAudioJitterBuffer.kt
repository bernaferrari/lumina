package com.luminaflex.engine.audio

import com.luminaflex.engine.quality.QualityLock

/** A decoded Sunshine Opus packet ready for timestamp-aware playback. */
data class SunshineAudioPacket(
    val sequence: Int,
    val rtpTimestamp: Long,
    val sampleRate: Int,
    val channels: Int,
    val pcmS16le: ByteArray,
)

data class SunshineAudioBufferStats(
    val queuedPackets: Int,
    val queuedBytes: Int,
    val droppedPackets: Long,
    val deliveredPackets: Long,
)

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
) {
    private data class Entry(val packet: SunshineAudioPacket, val bytes: Int)

    private val queue = mutableListOf<Entry>()
    private var queuedBytes = 0
    private var clockRemoteTimestamp: Long? = null
    private var clockLocalUs: Long? = null
    private var lastDeliveredTimestamp: Long? = null
    private var droppedPackets = 0L
    private var deliveredPackets = 0L
    private val lock = QualityLock()

    init {
        require(maxPackets > 0)
        require(maxBytes > 0)
        require(maxPacketBytes > 0 && maxPacketBytes <= maxBytes)
    }

    fun offer(packet: SunshineAudioPacket): Boolean = lock.withLock {
        val bytes = packet.pcmS16le.size
        if (packet.sampleRate !in setOf(8_000, 12_000, 16_000, 24_000, 48_000) ||
            packet.channels !in 1..2 ||
            bytes <= 0 ||
            bytes > maxPacketBytes
        ) {
            droppedPackets++
            return@withLock false
        }

        // RTP timestamps are the media identity here. Reject duplicate or
        // already-consumed packets; sequence numbers can legitimately wrap.
        if (queue.any { it.packet.rtpTimestamp == packet.rtpTimestamp } ||
            lastDeliveredTimestamp?.let { packet.rtpTimestamp <= it } == true) {
            droppedPackets++
            return@withLock false
        }

        while (queue.size >= maxPackets || queuedBytes > maxBytes - bytes) {
            val removed = queue.removeFirstOrNull() ?: break
            queuedBytes -= removed.bytes
            droppedPackets++
        }
        if (queue.size >= maxPackets || queuedBytes > maxBytes - bytes) {
            droppedPackets++
            return@withLock false
        }

        queue += Entry(packet, bytes)
        queue.sortBy { it.packet.rtpTimestamp }
        queuedBytes += bytes
        true
    }

    /** Release packets whose RTP media time is due at monotonic [nowUs]. */
    fun drain(nowUs: Long): List<SunshineAudioPacket> = lock.withLock {
        if (queue.isEmpty()) return@withLock emptyList()
        val localStart = clockLocalUs ?: nowUs.also { clockLocalUs = it }
        val remoteStart = clockRemoteTimestamp ?: queue.first().packet.rtpTimestamp.also { clockRemoteTimestamp = it }
        val elapsedUs = (nowUs - localStart).coerceAtLeast(0L)
        val dueRemoteTimestamp = remoteStart + queue.first().packet.sampleRate.toLong() * elapsedUs / 1_000_000L
        val ready = mutableListOf<SunshineAudioPacket>()
        while (queue.firstOrNull()?.packet?.rtpTimestamp?.let { it <= dueRemoteTimestamp } == true) {
            val entry = queue.removeAt(0)
            queuedBytes -= entry.bytes
            ready += entry.packet
            deliveredPackets++
            lastDeliveredTimestamp = entry.packet.rtpTimestamp
        }
        ready
    }

    fun reset() = lock.withLock {
        queue.clear()
        queuedBytes = 0
        clockRemoteTimestamp = null
        clockLocalUs = null
        lastDeliveredTimestamp = null
    }

    fun stats(): SunshineAudioBufferStats = lock.withLock {
        SunshineAudioBufferStats(
            queuedPackets = queue.size,
            queuedBytes = queuedBytes,
            droppedPackets = droppedPackets,
            deliveredPackets = deliveredPackets,
        )
    }
}
