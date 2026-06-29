package com.luminaflex.engine.quality

/**
 * A rung on the adaptive quality ladder, ordered best ([EXCELLENT]) to worst
 * ([CRITICAL]).
 *
 * Each level carries the stream configuration to request and the *exclusive*
 * network thresholds a sample must beat to qualify for that level
 * (latency strictly below [maxLatencyMs] and packet loss strictly below
 * [maxPacketLoss]). Packet loss is expressed as a fraction in `[0.0, 1.0]`,
 * matching [com.luminaflex.domain.model.StreamMetrics.packetLoss].
 */
enum class AdaptiveQualityLevel(
    val bitrateKbps: Int,
    val maxFps: Int,
    val width: Int,
    val height: Int,
    val maxLatencyMs: Double,
    val maxPacketLoss: Double,
) {
    EXCELLENT(bitrateKbps = 12_000, maxFps = 60, width = 1_920, height = 1_080, maxLatencyMs = 30.0,  maxPacketLoss = 0.01),
    GOOD     (bitrateKbps =  8_000, maxFps = 30, width = 1_920, height = 1_080, maxLatencyMs = 60.0,  maxPacketLoss = 0.03),
    FAIR     (bitrateKbps =  4_000, maxFps = 30, width = 1_280, height =   720, maxLatencyMs = 120.0, maxPacketLoss = 0.05),
    POOR     (bitrateKbps =  2_000, maxFps = 15, width =   960, height =   540, maxLatencyMs = 250.0, maxPacketLoss = 0.10),
    CRITICAL (bitrateKbps =    500, maxFps = 10, width =   640, height =   360, maxLatencyMs = Double.MAX_VALUE, maxPacketLoss = Double.MAX_VALUE);

    /** True when a sample with this latency/loss clears this level's thresholds. */
    fun qualifies(latencyMs: Double, packetLoss: Double): Boolean =
        latencyMs < maxLatencyMs && packetLoss < maxPacketLoss

    /** The next-better rung, or `null` when already at the top of the ladder. */
    val better: AdaptiveQualityLevel? get() = entries.getOrNull(ordinal - 1)

    /** The next-worse rung, or `null` when already at the bottom. */
    val worse: AdaptiveQualityLevel? get() = entries.getOrNull(ordinal + 1)
}
