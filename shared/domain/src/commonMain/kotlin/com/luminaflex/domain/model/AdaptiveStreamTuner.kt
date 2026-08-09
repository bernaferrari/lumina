package com.luminaflex.domain.model

/**
 * Adjusts stream parameters at runtime based on live metrics.
 * Steps resolution/bitrate down when the network struggles, back up when stable.
 */
class AdaptiveStreamTuner(private val ceiling: StreamQualityProfile, private val lockFrameRate: Boolean = true) {
    private val resolutionTiers =
        listOf(
            Resolution(1280, 720),
            Resolution.HD_1080P,
            Resolution(2560, 1440),
            Resolution.UHD_4K,
            Resolution.UHD_5K,
        )

    private var currentResolution = ceiling.resolution
    private var currentBitrateKbps = ceiling.targetBitrateKbps
    private var currentFps = ceiling.targetFps
    private var stableSamples = 0

    fun currentProfile(): StreamQualityProfile = StreamQualityProfile(
        preset = ceiling.preset,
        resolution = currentResolution,
        targetBitrateKbps = currentBitrateKbps,
        targetFps = currentFps,
        colorSpace = ceiling.colorSpace,
    )

    fun tune(metrics: StreamMetrics): StreamQualityProfile? {
        val stressed =
            metrics.latencyMs > 150.0 ||
                metrics.packetLoss > 0.05 ||
                metrics.jitterMs > 80.0 ||
                (metrics.fps > 0 && metrics.fps < currentFps * 0.65)

        val relaxed =
            metrics.latencyMs in 0.0..60.0 &&
                metrics.packetLoss < 0.01 &&
                metrics.jitterMs < 30.0

        val changed =
            when {
                stressed -> stepDown()
                relaxed -> stepUp()
                else -> {
                    stableSamples = 0
                    false
                }
            }

        return if (changed) currentProfile() else null
    }

    private fun stepDown(): Boolean {
        stableSamples = 0
        var changed = false

        val tierIndex =
            resolutionTiers
                .indexOfLast {
                    it.width <= currentResolution.width && it.height <= currentResolution.height
                }.coerceAtLeast(0)
        if (tierIndex > 0) {
            currentResolution = resolutionTiers[tierIndex - 1]
            changed = true
        }

        val floorBitrate = (ceiling.targetBitrateKbps * 0.35).toInt().coerceAtLeast(2_500)
        val nextBitrate = (currentBitrateKbps * 0.75).toInt().coerceAtLeast(floorBitrate)
        if (nextBitrate < currentBitrateKbps) {
            currentBitrateKbps = nextBitrate
            changed = true
        }

        if (!lockFrameRate) {
            val floorFps = 24
            val nextFps =
                when {
                    currentFps > 60 -> 60
                    currentFps > 30 -> 30
                    else -> floorFps
                }
            if (nextFps < currentFps) {
                currentFps = nextFps
                changed = true
            }
        }

        return changed
    }

    private fun stepUp(): Boolean {
        stableSamples++
        if (stableSamples < 3) return false

        stableSamples = 0
        var changed = false

        val tierIndex =
            resolutionTiers
                .indexOfLast {
                    it.width <= currentResolution.width && it.height <= currentResolution.height
                }.coerceAtLeast(0)
        val ceilingIndex =
            resolutionTiers
                .indexOfLast {
                    it.width <= ceiling.resolution.width && it.height <= ceiling.resolution.height
                }.coerceAtLeast(0)
        if (tierIndex < ceilingIndex) {
            currentResolution = resolutionTiers[tierIndex + 1]
            changed = true
        }

        val nextBitrate =
            (currentBitrateKbps * 1.15)
                .toInt()
                .coerceAtMost(ceiling.targetBitrateKbps)
        if (nextBitrate > currentBitrateKbps) {
            currentBitrateKbps = nextBitrate
            changed = true
        }

        if (!lockFrameRate) {
            val nextFps =
                when {
                    currentFps < 30 && ceiling.targetFps >= 30 -> 30
                    currentFps < 60 && ceiling.targetFps >= 60 -> 60
                    else -> ceiling.targetFps
                }.coerceAtMost(ceiling.targetFps)
            if (nextFps > currentFps) {
                currentFps = nextFps
                changed = true
            }
        }

        return changed
    }
}
