package com.luminaflex.engine.playback

import com.luminaflex.domain.model.VideoCodec

/** Identifies which side of a Sunshine session cannot use a preferred codec. */
enum class SunshineCodecCapabilitySide {
    HOST_ENCODER,
    VIEWER_DECODER,
}

/** Why a codec other than the preferred codec was selected. */
sealed interface SunshineCodecSelectionReason {
    /** The preferred codec is present in both capability sets. */
    data object PreferredCodec : SunshineCodecSelectionReason

    /** A lower-ranked mutually supported codec was selected. */
    data class Fallback(
        val preferredCodec: VideoCodec,
        val unsupportedBy: Set<SunshineCodecCapabilitySide>,
    ) : SunshineCodecSelectionReason {
        init {
            require(unsupportedBy.isNotEmpty()) { "A fallback must identify its unsupported side" }
        }
    }

    /** The host and viewer have no codec in common. */
    data object NoCommonCodec : SunshineCodecSelectionReason
}

/** The exact codec decision made before opening a Sunshine media session. */
data class SunshineCodecSelection(
    val selectedCodec: VideoCodec?,
    val mutualCodecs: List<VideoCodec>,
    val preferredCodec: VideoCodec,
    val reason: SunshineCodecSelectionReason,
) {
    init {
        require(mutualCodecs.distinct() == mutualCodecs) { "mutualCodecs must not contain duplicates" }
        require(selectedCodec == null || selectedCodec in mutualCodecs) {
            "selectedCodec must be one of the mutually supported codecs"
        }
        require((selectedCodec == null) == (reason is SunshineCodecSelectionReason.NoCommonCodec)) {
            "a missing codec selection must report NoCommonCodec"
        }
    }
}

private val DEFAULT_SUNSHINE_CODEC_FALLBACK_ORDER = listOf(
    VideoCodec.H265,
    VideoCodec.H264,
    VideoCodec.VP9,
    VideoCodec.VP8,
)

/**
 * Selects from the actual host-encoder/viewer-decoder intersection.
 *
 * The selected codec is never relabeled: if AV1 is unavailable and H264 is
 * selected, the result names H264 and carries a typed fallback reason.
 */
fun selectSunshineCodec(
    hostEncoders: Set<VideoCodec>,
    viewerDecoders: Set<VideoCodec>,
    preferredCodec: VideoCodec = VideoCodec.AV1,
    fallbackOrder: List<VideoCodec> = DEFAULT_SUNSHINE_CODEC_FALLBACK_ORDER,
): SunshineCodecSelection {
    val ordering = (listOf(preferredCodec) + fallbackOrder).distinct()
    val rank = ordering.withIndex().associate { (index, codec) -> codec to index }
    val mutual = hostEncoders
        .intersect(viewerDecoders)
        .sortedWith(compareBy<VideoCodec>({ rank[it] ?: Int.MAX_VALUE }, { it.ordinal }))

    val selected = mutual.firstOrNull()
    val reason = when {
        selected == null -> SunshineCodecSelectionReason.NoCommonCodec
        selected == preferredCodec -> SunshineCodecSelectionReason.PreferredCodec
        else -> SunshineCodecSelectionReason.Fallback(
            preferredCodec = preferredCodec,
            unsupportedBy = buildSet {
                if (preferredCodec !in hostEncoders) add(SunshineCodecCapabilitySide.HOST_ENCODER)
                if (preferredCodec !in viewerDecoders) add(SunshineCodecCapabilitySide.VIEWER_DECODER)
            },
        )
    }
    return SunshineCodecSelection(
        selectedCodec = selected,
        mutualCodecs = mutual,
        preferredCodec = preferredCodec,
        reason = reason,
    )
}

/** A frame identity used by the platform-neutral backpressure model. */
data class SunshinePlaybackFrame(
    val sequence: Long,
    val captureTimestampUs: Long,
    val keyframe: Boolean = false,
) {
    init {
        require(sequence >= 0) { "sequence must be non-negative" }
        require(captureTimestampUs >= 0) { "captureTimestampUs must be non-negative" }
    }
}

data class SunshineFrameQueueBounds(
    val maxCount: Int,
    val maxAgeMs: Long,
) {
    init {
        require(maxCount > 0) { "maxCount must be positive" }
        require(maxAgeMs >= 0) { "maxAgeMs must be non-negative" }
    }
}

data class SunshineQueuedFrame(
    val frame: SunshinePlaybackFrame,
    val enqueuedAtMs: Long,
)

data class SunshineFrameQueueOffer(
    val accepted: Boolean,
    val evictedFrames: Int,
    val snapshot: SunshineFrameQueueSnapshot,
)

data class SunshineFrameQueueSnapshot(
    val queuedCount: Int,
    val oldestAgeMs: Long,
    val droppedFrames: Long,
    val bounds: SunshineFrameQueueBounds,
)

/**
 * FIFO frame retention with both count and monotonic age bounds.
 *
 * Expired frames are discarded before every observable operation. This keeps
 * congestion from turning into unbounded latency even when the consumer is
 * temporarily slower than the producer.
 */
class SunshineFrameBackpressureQueue(
    private val bounds: SunshineFrameQueueBounds,
) {
    private val queue = ArrayDeque<SunshineQueuedFrame>()
    private var droppedFrames = 0L
    private var lastObservedAtMs: Long? = null

    fun offer(frame: SunshinePlaybackFrame, nowMs: Long): SunshineFrameQueueOffer {
        observe(nowMs)
        expire(nowMs)

        var evicted = 0
        while (queue.size >= bounds.maxCount) {
            queue.removeFirst()
            droppedFrames++
            evicted++
        }
        queue.addLast(SunshineQueuedFrame(frame = frame, enqueuedAtMs = nowMs))
        return SunshineFrameQueueOffer(
            accepted = true,
            evictedFrames = evicted,
            snapshot = snapshot(nowMs),
        )
    }

    fun poll(nowMs: Long): SunshineQueuedFrame? {
        observe(nowMs)
        expire(nowMs)
        return queue.removeFirstOrNull()
    }

    fun snapshot(nowMs: Long): SunshineFrameQueueSnapshot {
        observe(nowMs)
        expire(nowMs)
        val oldestAge = queue.firstOrNull()?.let { nowMs - it.enqueuedAtMs } ?: 0L
        return SunshineFrameQueueSnapshot(
            queuedCount = queue.size,
            oldestAgeMs = oldestAge,
            droppedFrames = droppedFrames,
            bounds = bounds,
        )
    }

    private fun observe(nowMs: Long) {
        require(nowMs >= 0) { "nowMs must be non-negative" }
        val previous = lastObservedAtMs
        require(previous == null || nowMs >= previous) { "nowMs must be monotonic" }
        lastObservedAtMs = nowMs
    }

    private fun expire(nowMs: Long) {
        while (queue.firstOrNull()?.let { nowMs - it.enqueuedAtMs > bounds.maxAgeMs } == true) {
            queue.removeFirst()
            droppedFrames++
        }
    }
}

data class SunshineKeyframeRequestPolicy(
    val minimumIntervalMs: Long,
) {
    init {
        require(minimumIntervalMs >= 0) { "minimumIntervalMs must be non-negative" }
    }
}

/** Monotonic gate preventing repeated keyframe requests during congestion. */
class SunshineKeyframeRequestGate(
    private val policy: SunshineKeyframeRequestPolicy,
) {
    private var lastRequestAtMs: Long? = null

    fun tryRequest(nowMs: Long): Boolean {
        require(nowMs >= 0) { "nowMs must be non-negative" }
        val previous = lastRequestAtMs
        if (previous != null) {
            require(nowMs >= previous) { "nowMs must be monotonic" }
        }
        if (previous != null && nowMs - previous < policy.minimumIntervalMs) return false
        lastRequestAtMs = nowMs
        return true
    }

    fun reset() {
        lastRequestAtMs = null
    }
}

/** Independent pipeline counters; no stage implicitly increments another. */
data class SunshinePlaybackCounters(
    val deliveredFrames: Long = 0,
    val decodedFrames: Long = 0,
    val presentedFrames: Long = 0,
) {
    init {
        require(deliveredFrames >= 0) { "deliveredFrames must be non-negative" }
        require(decodedFrames >= 0) { "decodedFrames must be non-negative" }
        require(presentedFrames >= 0) { "presentedFrames must be non-negative" }
    }

    fun recordDelivered(count: Long = 1): SunshinePlaybackCounters {
        require(count > 0) { "count must be positive" }
        return copy(deliveredFrames = deliveredFrames + count)
    }

    fun recordDecoded(count: Long = 1): SunshinePlaybackCounters {
        require(count > 0) { "count must be positive" }
        return copy(decodedFrames = decodedFrames + count)
    }

    fun recordPresented(count: Long = 1): SunshinePlaybackCounters {
        require(count > 0) { "count must be positive" }
        return copy(presentedFrames = presentedFrames + count)
    }
}
