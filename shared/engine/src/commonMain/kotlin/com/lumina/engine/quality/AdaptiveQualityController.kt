package com.lumina.engine.quality

import com.lumina.domain.model.StreamMetrics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.time.TimeSource

/**
 * Automatically adjusts bitrate, frame rate, and resolution based on real-time
 * network conditions.
 *
 * Feed live metrics via [updateMetrics]; the controller drives
 * [onConfigChange] (typically wired to `protocolEngine.sendStreamConfig(...)`)
 * whenever the requested stream configuration changes. The active quality level
 * is exposed through [level] for UI display.
 *
 * Latency and loss are smoothed with an EMA. A downgrade requires both fresh
 * and smoothed congestion for at least three samples over two seconds. Recovery
 * requires ten healthy samples over ten seconds, with 20% threshold headroom.
 * Automatic changes are at least ten seconds apart, independent of telemetry
 * frequency. Manual presets take effect immediately.
 *
 * Packet loss is treated as a fraction `[0.0, 1.0]` and latency in milliseconds,
 * matching [StreamMetrics].
 *
 * All mutating entry points are internally synchronized: [updateMetrics] may be
 * called from the metrics observer while [setPreset] runs inside an intent on
 * another dispatcher without racing.
 */
class AdaptiveQualityController(
    private val onConfigChange: (bitrateKbps: Int, maxFps: Int, maxWidth: Int, maxHeight: Int) -> Unit,
    initialPreset: QualityPreset = QualityPreset.AUTO,
    private val nowMillis: () -> Long = TimeSource.Monotonic.markNow().let { origin ->
        { origin.elapsedNow().inWholeMilliseconds }
    },
) {
    private val lock = QualityLock()
    private val window = ArrayDeque<StreamMetrics>(WINDOW_SIZE)
    private var emaLatencyMs = 0.0
    private var emaPacketLoss = 0.0
    private var emaSeeded = false
    private var consecutiveStableSamples = 0
    private var stableSinceMs: Long? = null
    private var consecutiveDegradedSamples = 0
    private var degradedSinceMs: Long? = null
    private var lastAutomaticChangeMs: Long? = null
    private var lastEvidenceMs: Long? = null

    private var preset: QualityPreset = initialPreset

    private val _level = MutableStateFlow(presetCap(initialPreset))

    /** The currently requested quality level, for UI display. */
    val level: StateFlow<AdaptiveQualityLevel> = _level.asStateFlow()

    /** The currently active user preset. */
    fun currentPreset(): QualityPreset = lock.withLock { preset }

    /**
     * Switches the active preset.
     *
     * [QualityPreset.AUTO] (re-)enables adaptation; any manual preset freezes
     * the stream at that preset's fixed level immediately.
     */
    fun setPreset(preset: QualityPreset) = lock.withLock {
        if (this.preset == preset) return@withLock
        this.preset = preset
        resetEvidence()
        lastAutomaticChangeMs = null
        emaSeeded = false
        window.clear()
        val cap = presetCap(preset)
        if (preset != QualityPreset.AUTO) {
            // Manual preset: lock to its fixed level.
            applyLevel(cap)
        } else if (_level.value.ordinal < cap.ordinal) {
            // Resuming AUTO: never sit above the cap, otherwise adapt from here.
            applyLevel(cap)
        }
    }

    /**
     * Ingests a fresh metric sample and adapts if warranted.
     *
     * No-op beyond metrics bookkeeping while a manual (non-AUTO) preset is
     * active — the stream stays frozen at the preset's level.
     */
    fun updateMetrics(metrics: StreamMetrics) = lock.withLock {
        // Unknown/invalid readings are not evidence of congestion. Once NaN
        // or infinity enters an EMA, finite samples cannot repair that average.
        if (!metrics.latencyMs.isFinite() || !metrics.packetLoss.isFinite()) {
            resetEvidence()
            window.clear()
            return@withLock
        }

        // Rolling window of the last WINDOW_SIZE samples.
        window.addLast(metrics)
        while (window.size > WINDOW_SIZE) window.removeFirst()

        // EMA of latency and packet loss.
        val latencyMs = metrics.latencyMs.coerceAtLeast(0.0)
        val packetLoss = metrics.packetLoss.coerceAtLeast(0.0)
        if (!emaSeeded) {
            emaLatencyMs = latencyMs
            emaPacketLoss = packetLoss
            emaSeeded = true
        } else {
            emaLatencyMs += EMA_ALPHA * (latencyMs - emaLatencyMs)
            emaPacketLoss += EMA_ALPHA * (packetLoss - emaPacketLoss)
        }

        if (preset != QualityPreset.AUTO) return@withLock // frozen

        adapt()
    }

    // Distance adds a fixed RTT even when video is arriving smoothly. Discount
    // that floor only with sustained frame delivery, no growing queues, and
    // low loss. Keep enough latency for GOOD (1080p/30), never force 60 fps.
    private fun propagationAllowance(): Double {
        if (window.size < REQUIRED_DEGRADED_SAMPLES) return 0.0
        val baseline = window.minOf { it.latencyMs }
        if (baseline < AdaptiveQualityLevel.GOOD.maxLatencyMs) return 0.0
        val first = window.first()
        val steady = window.all {
            it.latencyMs - baseline <= 15.0 && it.packetLoss in 0.0..<0.01 &&
                it.deliveredFps >= 10.0 && it.presentedFps >= it.deliveredFps * 0.9 &&
                it.backpressureEvents == first.backpressureEvents &&
                (it.queueCapacity == 0 || it.queueDepth <= it.queueCapacity / 2)
        }
        return if (steady) baseline - AdaptiveQualityLevel.EXCELLENT.maxLatencyMs else 0.0
    }

    private fun adapt() {
        val latest = window.last()
        val now = nowMillis()
        if (lastEvidenceMs?.let { now - it > MAX_EVIDENCE_GAP_MS } == true) {
            resetEvidence()
            window.clear()
            window.addLast(latest)
        }
        lastEvidenceMs = now
        val current = _level.value
        val cap = presetCap(preset)
        val allowance = propagationAllowance()
        val currentDelay = (latest.latencyMs - allowance).coerceAtLeast(0.0)
        val averageDelay = (emaLatencyMs - allowance).coerceAtLeast(0.0)
        // Both observations must support congestion: stale EMA after a single
        // RTT spike must not keep collecting downgrade evidence on healthy data.
        val downTarget = listOf(
            levelFor(averageDelay, emaPacketLoss),
            levelFor(currentDelay, latest.packetLoss.coerceAtLeast(0.0)),
        ).minBy { it.ordinal }
        if (downTarget.ordinal > current.ordinal) {
            consecutiveStableSamples = 0
            stableSinceMs = null
            if (degradedSinceMs == null) degradedSinceMs = now
            consecutiveDegradedSamples++
            if (consecutiveDegradedSamples >= REQUIRED_DEGRADED_SAMPLES &&
                now - requireNotNull(degradedSinceMs) >= DEGRADATION_DURATION_MS &&
                canChangeAt(now)
            ) {
                applyAutomaticLevel(downTarget, now)
            }
            return
        }
        consecutiveDegradedSamples = 0
        degradedSinceMs = null

        val upTarget = current.better?.takeIf { it.ordinal >= cap.ordinal }
        if (upTarget != null &&
            upTarget.qualifies(averageDelay / RECOVERY_HEADROOM, emaPacketLoss / RECOVERY_HEADROOM) &&
            upTarget.qualifies(currentDelay / RECOVERY_HEADROOM, latest.packetLoss / RECOVERY_HEADROOM)
        ) {
            if (stableSinceMs == null) stableSinceMs = now
            consecutiveStableSamples++
            if (consecutiveStableSamples >= REQUIRED_STABLE_SAMPLES &&
                now - requireNotNull(stableSinceMs) >= RECOVERY_DURATION_MS &&
                canChangeAt(now)
            ) {
                applyAutomaticLevel(upTarget, now)
            }
        } else {
            consecutiveStableSamples = 0
            stableSinceMs = null
        }
    }

    private fun canChangeAt(now: Long): Boolean = lastAutomaticChangeMs?.let { now - it >= MIN_CHANGE_INTERVAL_MS } ?: true

    private fun applyAutomaticLevel(level: AdaptiveQualityLevel, now: Long) {
        lastAutomaticChangeMs = now
        resetEvidence()
        applyLevel(level)
    }

    private fun resetEvidence() {
        consecutiveStableSamples = 0
        stableSinceMs = null
        consecutiveDegradedSamples = 0
        degradedSinceMs = null
    }

    private fun applyLevel(level: AdaptiveQualityLevel) {
        if (_level.value == level) return
        _level.value = level
        onConfigChange(level.bitrateKbps, level.maxFps, level.width, level.height)
    }

    /** Best level the current conditions clear, or [AdaptiveQualityLevel.CRITICAL]. */
    private fun levelFor(latencyMs: Double, packetLoss: Double): AdaptiveQualityLevel {
        for (candidate in AdaptiveQualityLevel.entries) {
            if (candidate.qualifies(latencyMs, packetLoss)) return candidate
        }
        return AdaptiveQualityLevel.CRITICAL
    }

    /** The fixed quality level (and AUTO ceiling) for a given preset. */
    private fun presetCap(preset: QualityPreset): AdaptiveQualityLevel = when (preset) {
        QualityPreset.AUTO -> AdaptiveQualityLevel.EXCELLENT
        QualityPreset.QUALITY -> AdaptiveQualityLevel.EXCELLENT
        QualityPreset.BALANCED -> AdaptiveQualityLevel.GOOD
        QualityPreset.LOW_BANDWIDTH -> AdaptiveQualityLevel.POOR
    }

    private companion object {
        const val WINDOW_SIZE = 10
        const val EMA_ALPHA = 0.3
        const val REQUIRED_DEGRADED_SAMPLES = 3
        const val DEGRADATION_DURATION_MS = 2_000L
        const val REQUIRED_STABLE_SAMPLES = 10
        const val RECOVERY_DURATION_MS = 10_000L
        const val MIN_CHANGE_INTERVAL_MS = 10_000L
        const val RECOVERY_HEADROOM = 0.8
        const val MAX_EVIDENCE_GAP_MS = 5_000L
    }
}
