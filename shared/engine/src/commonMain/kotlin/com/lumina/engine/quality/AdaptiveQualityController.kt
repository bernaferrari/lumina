package com.lumina.engine.quality

import com.lumina.domain.model.StreamMetrics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Automatically adjusts bitrate, frame rate, and resolution based on real-time
 * network conditions.
 *
 * Feed live metrics via [updateMetrics]; the controller drives
 * [onConfigChange] (typically wired to `protocolEngine.sendStreamConfig(...)`)
 * whenever the requested stream configuration changes. The active quality level
 * is exposed through [level] for UI display.
 *
 * Algorithm (deliberately simple, no ML):
 * 1. A rolling window of the last [WINDOW_SIZE] metric samples is retained.
 * 2. An EMA ([EMA_ALPHA]) of latency and packet loss smooths the signal.
 * 3. A quality ladder ([AdaptiveQualityLevel]) maps smoothed conditions to a
 *    target rung.
 * 4. Asymmetric hysteresis:
 *    - **Step DOWN immediately** on degradation. The down-target is the *worse*
 *      of the smoothed and the latest sample, so a single bad reading reacts
 *      without waiting for the EMA to catch up.
 *    - **Step UP** only after [REQUIRED_STABLE_SAMPLES] consecutive samples in
 *      which the EMA clears the next-better rung — one rung at a time.
 * 5. The active level never exceeds the user-selected [QualityPreset] cap.
 * 6. A non-AUTO preset freezes the controller at the preset's fixed level.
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
) {
    private val lock = QualityLock()
    private val window = ArrayDeque<StreamMetrics>(WINDOW_SIZE)
    private var emaLatencyMs = 0.0
    private var emaPacketLoss = 0.0
    private var emaSeeded = false
    private var consecutiveStableSamples = 0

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
        consecutiveStableSamples = 0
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
        if (!metrics.latencyMs.isFinite() || !metrics.packetLoss.isFinite()) return@withLock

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
            emaLatencyMs = EMA_ALPHA * latencyMs + (1.0 - EMA_ALPHA) * emaLatencyMs
            emaPacketLoss = EMA_ALPHA * packetLoss + (1.0 - EMA_ALPHA) * emaPacketLoss
        }

        if (preset != QualityPreset.AUTO) return@withLock // frozen

        adapt()
    }

    private fun adapt() {
        val latest = window.last()
        val latestLatencyMs = latest.latencyMs.coerceAtLeast(0.0)
        val latestPacketLoss = latest.packetLoss.coerceAtLeast(0.0)
        val current = _level.value
        val cap = presetCap(preset)

        // Downward decision: the worse of smoothed and latest, for immediacy.
        val downTarget =
            worseOf(
                levelFor(emaLatencyMs, emaPacketLoss),
                levelFor(latestLatencyMs, latestPacketLoss),
            )
        if (downTarget.ordinal > current.ordinal) {
            applyLevel(downTarget) // down-targets are always within the cap
            consecutiveStableSamples = 0
            return
        }

        // Upward decision: climb one rung after sustained stable conditions,
        // never past the preset cap.
        val upTarget = current.better?.takeIf { it.ordinal >= cap.ordinal }
        if (upTarget != null && upTarget.qualifies(emaLatencyMs, emaPacketLoss)) {
            if (++consecutiveStableSamples >= REQUIRED_STABLE_SAMPLES) {
                consecutiveStableSamples = 0
                applyLevel(upTarget)
            }
        } else {
            consecutiveStableSamples = 0
        }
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

    private fun worseOf(a: AdaptiveQualityLevel, b: AdaptiveQualityLevel): AdaptiveQualityLevel = if (a.ordinal >= b.ordinal) a else b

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
        const val REQUIRED_STABLE_SAMPLES = 5
    }
}
