package com.lumina.engine.quality

import com.lumina.domain.model.StreamMetrics
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AdaptiveQualityControllerTest {
    private data class EmittedConfig(val bitrateKbps: Int, val maxFps: Int, val maxWidth: Int, val maxHeight: Int)

    /** Controller whose [onConfigChange] captures every emission. */
    private fun capturingController(
        preset: QualityPreset = QualityPreset.AUTO,
        emitted: MutableList<EmittedConfig> = mutableListOf(),
    ): Pair<AdaptiveQualityController, MutableList<EmittedConfig>> {
        var now = 0L
        return Pair(
            AdaptiveQualityController(
                onConfigChange = { bitrate, fps, w, h ->
                    emitted.add(EmittedConfig(bitrate, fps, w, h))
                },
                initialPreset = preset,
                nowMillis = { now.also { now += 1_000 } },
            ),
            emitted,
        )
    }

    private fun metrics(latencyMs: Double, packetLoss: Double = 0.0) = StreamMetrics(latencyMs = latencyMs, packetLoss = packetLoss)

    @Test
    fun stableDistancePreservesTextResolutionButQueuePressureStillDegrades() {
        val (controller, _) = capturingController()
        val smooth = StreamMetrics(latencyMs = 155.0, deliveredFps = 30.0, presentedFps = 30.0, queueCapacity = 4)
        repeat(15) { controller.updateMetrics(smooth.copy(latencyMs = 155.0 + it % 4)) }
        assertEquals(AdaptiveQualityLevel.GOOD, controller.level.value)
        repeat(4) { controller.updateMetrics(smooth.copy(queueDepth = 4)) }
        assertEquals(AdaptiveQualityLevel.POOR, controller.level.value)
    }

    @Test
    fun steadyRttDoesNotExcuseLossOrStalledPresentation() {
        val sample = StreamMetrics(latencyMs = 155.0, deliveredFps = 30.0, presentedFps = 30.0)
        for (bad in listOf(sample.copy(packetLoss = 0.08), sample.copy(presentedFps = 3.0))) {
            val (controller, _) = capturingController()
            repeat(3) { controller.updateMetrics(bad) }
            assertEquals(AdaptiveQualityLevel.POOR, controller.level.value)
        }
    }

    private fun configOf(level: AdaptiveQualityLevel) = EmittedConfig(level.bitrateKbps, level.maxFps, level.width, level.height)

    @Test
    fun transientRttBurstsDoNotResizeTheDesktop() {
        val (controller, emitted) = capturingController()
        repeat(3) {
            repeat(12) { controller.updateMetrics(metrics(4.0)) }
            controller.updateMetrics(metrics(75.0))
            controller.updateMetrics(metrics(4.0))
        }
        assertTrue(emitted.isEmpty(), "An isolated RTT spike must not resize or blur the desktop: $emitted")
        assertEquals(AdaptiveQualityLevel.EXCELLENT, controller.level.value)
    }

    @Test
    fun rapidTelemetryCannotCompressTheCongestionEvidenceDuration() {
        var now = 0L
        val emitted = mutableListOf<EmittedConfig>()
        val controller = AdaptiveQualityController(
            onConfigChange = { b, f, w, h -> emitted.add(EmittedConfig(b, f, w, h)) },
            nowMillis = { now },
        )
        repeat(100) { controller.updateMetrics(metrics(80.0)) }
        assertTrue(emitted.isEmpty(), "Many samples at one instant are not sustained congestion")
        now = 1_999
        controller.updateMetrics(metrics(80.0))
        assertTrue(emitted.isEmpty())
        now = 2_000
        controller.updateMetrics(metrics(80.0))
        assertEquals(listOf(configOf(AdaptiveQualityLevel.FAIR)), emitted)
        repeat(100) { controller.updateMetrics(metrics(4.0)) }
        assertEquals(AdaptiveQualityLevel.FAIR, controller.level.value, "Recovery also needs elapsed time")
    }

    @Test
    fun automaticConfigChangesStayTenSecondsApartAndManualChoiceIsImmediate() {
        var now = 0L
        val changes = mutableListOf<Long>()
        val controller = AdaptiveQualityController(
            onConfigChange = { _, _, _, _ -> changes += now },
            nowMillis = { now },
        )
        repeat(3) {
            controller.updateMetrics(metrics(40.0))
            now += 1_000
        }
        assertEquals(listOf(2_000L), changes)
        repeat(8) {
            controller.updateMetrics(metrics(200.0))
            now += 1_000
        }
        assertEquals(listOf(2_000L), changes, "A worse burst cannot reconfigure during cooldown")
        now = 12_000
        controller.updateMetrics(metrics(200.0))
        assertEquals(listOf(2_000L, 12_000L), changes)
        controller.setPreset(QualityPreset.QUALITY)
        assertEquals(AdaptiveQualityLevel.EXCELLENT, controller.level.value)
        assertEquals(listOf(2_000L, 12_000L, 12_000L), changes)
    }

    @Test
    fun recoveryRequiresHeadroomInsteadOfOscillatingAtTheRungBoundary() {
        val (controller, emitted) = capturingController()
        repeat(3) { controller.updateMetrics(metrics(40.0)) }
        assertEquals(AdaptiveQualityLevel.GOOD, controller.level.value)
        repeat(60) { controller.updateMetrics(metrics(29.0)) }
        assertEquals(AdaptiveQualityLevel.GOOD, controller.level.value)
        repeat(30) { controller.updateMetrics(metrics(20.0)) }
        assertEquals(AdaptiveQualityLevel.EXCELLENT, controller.level.value)
        assertEquals(listOf(configOf(AdaptiveQualityLevel.GOOD), configOf(AdaptiveQualityLevel.EXCELLENT)), emitted)
    }

    @Test
    fun telemetryGapsBreakCongestionEvidence() {
        var now = 0L
        val controller = AdaptiveQualityController(onConfigChange = { _, _, _, _ -> }, nowMillis = { now })
        repeat(2) {
            controller.updateMetrics(metrics(80.0))
            now += 1_000
        }
        now += 10_000
        controller.updateMetrics(metrics(80.0))
        assertEquals(AdaptiveQualityLevel.EXCELLENT, controller.level.value)
    }

    @Test
    fun startsAtPresetCapAndEmitsNothingUntilConditionsChange() {
        val (controller, emitted) = capturingController()
        // AUTO cap is EXCELLENT; no metrics yet, so nothing is emitted.
        assertEquals(AdaptiveQualityLevel.EXCELLENT, controller.level.value)
        assertTrue(emitted.isEmpty())
    }

    @Test
    fun sustainedHighLatencyTriggersStepDown() {
        val (controller, emitted) = capturingController()

        // Sustained degradation spans three samples and two elapsed seconds.
        repeat(3) { controller.updateMetrics(metrics(latencyMs = 200.0)) }

        assertEquals(AdaptiveQualityLevel.POOR, controller.level.value)
        assertEquals(listOf(configOf(AdaptiveQualityLevel.POOR)), emitted)
    }

    @Test
    fun extremeLatencyStepsDownToCritical() {
        val (controller, emitted) = capturingController()

        repeat(3) { controller.updateMetrics(metrics(latencyMs = 400.0)) }

        assertEquals(AdaptiveQualityLevel.CRITICAL, controller.level.value)
        assertEquals(listOf(configOf(AdaptiveQualityLevel.CRITICAL)), emitted)
    }

    @Test
    fun highPacketLossTriggersStepDown() {
        val (controller, emitted) = capturingController()

        // 8% loss fails FAIR (<5%) but clears POOR (<10%).
        repeat(3) { controller.updateMetrics(metrics(latencyMs = 10.0, packetLoss = 0.08)) }

        assertEquals(AdaptiveQualityLevel.POOR, controller.level.value)
        assertEquals(listOf(configOf(AdaptiveQualityLevel.POOR)), emitted)
    }

    @Test
    fun stepDownCanSkipMultipleRungs() {
        val (controller, emitted) = capturingController()

        repeat(3) { controller.updateMetrics(metrics(latencyMs = 300.0, packetLoss = 0.20)) }

        // Sustained severe congestion can skip multiple rungs.
        assertEquals(AdaptiveQualityLevel.CRITICAL, controller.level.value)
        assertEquals(listOf(configOf(AdaptiveQualityLevel.CRITICAL)), emitted)
    }

    @Test
    fun recoveryRequiresSustainedGoodMetricsNotASingleGoodSample() {
        val (controller, emitted) = capturingController()

        // Degrade to POOR.
        repeat(3) { controller.updateMetrics(metrics(latencyMs = 200.0)) }
        assertEquals(AdaptiveQualityLevel.POOR, controller.level.value)
        val degradedLevel = controller.level.value

        // One good sample must NOT recover — adaptation does not flap on noise.
        controller.updateMetrics(metrics(latencyMs = 20.0))
        assertEquals(AdaptiveQualityLevel.POOR, controller.level.value)

        // Feed good samples one at a time until the level finally improves.
        var samplesToRecover = 0
        while (controller.level.value == degradedLevel && samplesToRecover < 50) {
            controller.updateMetrics(metrics(latencyMs = 20.0))
            samplesToRecover++
        }

        assertTrue(samplesToRecover >= 2, "recovery must require sustained metrics, not a single sample")
        assertTrue(controller.level.value.ordinal < degradedLevel.ordinal, "level must have improved")
    }

    @Test
    fun recoveryStepsUpOneRungAtATime() {
        val (controller, emitted) = capturingController()

        repeat(3) { controller.updateMetrics(metrics(latencyMs = 300.0, packetLoss = 0.20)) }
        assertEquals(AdaptiveQualityLevel.CRITICAL, controller.level.value)

        // Sustained excellent conditions; observe the climb CRITICAL -> POOR -> ...
        val climb = mutableListOf<AdaptiveQualityLevel>()
        repeat(60) {
            controller.updateMetrics(metrics(latencyMs = 10.0))
            if (controller.level.value != climb.lastOrNull()) climb.add(controller.level.value)
        }

        // Each upward transition advances by exactly one rung.
        assertEquals(AdaptiveQualityLevel.CRITICAL, climb.first())
        for (i in 1 until climb.size) {
            assertEquals(1, climb[i - 1].ordinal - climb[i].ordinal, "must climb one rung at a time")
        }
        // ...and never above the AUTO cap (EXCELLENT).
        assertEquals(AdaptiveQualityLevel.EXCELLENT, climb.last())
    }

    @Test
    fun autoCapIsExcellentAndNeverExceeded() {
        val (controller, emitted) = capturingController()

        // Already at the cap; even pristine conditions cannot push higher.
        repeat(20) { controller.updateMetrics(metrics(latencyMs = 1.0)) }

        assertEquals(AdaptiveQualityLevel.EXCELLENT, controller.level.value)
        assertTrue(emitted.isEmpty(), "no emission while already at cap")
    }

    @Test
    fun manualPresetFreezesAdaptation() {
        val (controller, emitted) = capturingController()

        // Degrade under AUTO first.
        repeat(3) { controller.updateMetrics(metrics(latencyMs = 200.0)) }
        assertEquals(AdaptiveQualityLevel.POOR, controller.level.value)
        emitted.clear()

        // Switching to a manual preset locks the level immediately...
        controller.setPreset(QualityPreset.QUALITY)
        assertEquals(AdaptiveQualityLevel.EXCELLENT, controller.level.value)
        assertEquals(listOf(configOf(AdaptiveQualityLevel.EXCELLENT)), emitted)

        // ...and frozen: terrible metrics must NOT move it.
        repeat(10) { controller.updateMetrics(metrics(latencyMs = 500.0, packetLoss = 0.5)) }
        assertEquals(AdaptiveQualityLevel.EXCELLENT, controller.level.value)
    }

    @Test
    fun eachManualPresetFreezesAtItsOwnLevel() {
        // BALANCED -> GOOD.
        val (balanced, balancedEmitted) = capturingController()
        balanced.setPreset(QualityPreset.BALANCED)
        assertEquals(AdaptiveQualityLevel.GOOD, balanced.level.value)
        repeat(5) { balanced.updateMetrics(metrics(latencyMs = 500.0)) }
        assertEquals(AdaptiveQualityLevel.GOOD, balanced.level.value)
        assertEquals(listOf(configOf(AdaptiveQualityLevel.GOOD)), balancedEmitted)

        // LOW_BANDWIDTH -> POOR.
        val (lowBw, lowBwEmitted) = capturingController()
        lowBw.setPreset(QualityPreset.LOW_BANDWIDTH)
        assertEquals(AdaptiveQualityLevel.POOR, lowBw.level.value)
        repeat(5) { lowBw.updateMetrics(metrics(latencyMs = 10.0)) } // great network, still frozen
        assertEquals(AdaptiveQualityLevel.POOR, lowBw.level.value)
        assertEquals(listOf(configOf(AdaptiveQualityLevel.POOR)), lowBwEmitted)
    }

    @Test
    fun initialManualPresetFreezesFromConstruction() {
        val emitted = mutableListOf<EmittedConfig>()
        val controller =
            AdaptiveQualityController(
                onConfigChange = { b, f, w, h -> emitted.add(EmittedConfig(b, f, w, h)) },
                initialPreset = QualityPreset.LOW_BANDWIDTH,
            )
        assertEquals(AdaptiveQualityLevel.POOR, controller.level.value)
        assertTrue(emitted.isEmpty(), "construction sets the level without emitting")

        // Frozen from the start: metrics do nothing.
        repeat(10) { controller.updateMetrics(metrics(latencyMs = 10.0)) }
        assertEquals(AdaptiveQualityLevel.POOR, controller.level.value)
        assertTrue(emitted.isEmpty())
    }

    @Test
    fun resumingAutoReenablesAdaptation() {
        val (controller, emitted) = capturingController()

        controller.setPreset(QualityPreset.QUALITY) // frozen at EXCELLENT
        assertEquals(AdaptiveQualityLevel.EXCELLENT, controller.level.value)
        repeat(3) { controller.updateMetrics(metrics(latencyMs = 300.0, packetLoss = 0.20)) } // ignored while frozen
        assertEquals(AdaptiveQualityLevel.EXCELLENT, controller.level.value)

        controller.setPreset(QualityPreset.AUTO) // adapt again
        repeat(3) { controller.updateMetrics(metrics(latencyMs = 300.0, packetLoss = 0.20)) } // now collects congestion evidence
        assertEquals(AdaptiveQualityLevel.CRITICAL, controller.level.value)
    }

    @Test
    fun boundaryExactlyAtLatencyThresholdFallsToNextRung() {
        // Strict `<`: exactly 30ms does NOT clear EXCELLENT (needs <30) -> GOOD.
        val (atThirty, e1) = capturingController()
        repeat(3) { atThirty.updateMetrics(metrics(latencyMs = 30.0)) }
        assertEquals(AdaptiveQualityLevel.GOOD, atThirty.level.value)
        assertEquals(listOf(configOf(AdaptiveQualityLevel.GOOD)), e1)

        // Just under clears EXCELLENT -> no step down from the cap.
        val (justUnder, e2) = capturingController()
        justUnder.updateMetrics(metrics(latencyMs = 29.999))
        assertEquals(AdaptiveQualityLevel.EXCELLENT, justUnder.level.value)
        assertTrue(e2.isEmpty())

        // Exactly 60 -> GOOD fails (<60) -> FAIR.
        val (atSixty, _) = capturingController()
        repeat(3) { atSixty.updateMetrics(metrics(latencyMs = 60.0)) }
        assertEquals(AdaptiveQualityLevel.FAIR, atSixty.level.value)

        // Exactly 120 -> FAIR fails (<120) -> POOR.
        val (at120, _) = capturingController()
        repeat(3) { at120.updateMetrics(metrics(latencyMs = 120.0)) }
        assertEquals(AdaptiveQualityLevel.POOR, at120.level.value)

        // Exactly 250 -> POOR fails (<250) -> CRITICAL.
        val (at250, _) = capturingController()
        repeat(3) { at250.updateMetrics(metrics(latencyMs = 250.0)) }
        assertEquals(AdaptiveQualityLevel.CRITICAL, at250.level.value)

        // Just under 250 still clears POOR.
        val (justUnder250, _) = capturingController()
        repeat(3) { justUnder250.updateMetrics(metrics(latencyMs = 249.999)) }
        assertEquals(AdaptiveQualityLevel.POOR, justUnder250.level.value)
    }

    @Test
    fun boundaryExactlyAtPacketLossThresholdFallsToNextRung() {
        // Exactly 1% (0.01) does NOT clear EXCELLENT (needs <0.01) -> GOOD.
        val (controller, emitted) = capturingController()
        repeat(3) { controller.updateMetrics(metrics(latencyMs = 10.0, packetLoss = 0.01)) }
        assertEquals(AdaptiveQualityLevel.GOOD, controller.level.value)
        assertEquals(listOf(configOf(AdaptiveQualityLevel.GOOD)), emitted)

        // Just under 1% clears EXCELLENT.
        val (justUnder, e2) = capturingController()
        justUnder.updateMetrics(metrics(latencyMs = 10.0, packetLoss = 0.00999))
        assertEquals(AdaptiveQualityLevel.EXCELLENT, justUnder.level.value)
        assertTrue(e2.isEmpty())
    }

    @Test
    fun rollingWindowIsBoundedToTenSamples() {
        // Feeding >10 samples must not throw and adaptation must stay well-behaved.
        val (controller, _) = capturingController()
        repeat(50) { controller.updateMetrics(metrics(latencyMs = 20.0)) }
        assertEquals(AdaptiveQualityLevel.EXCELLENT, controller.level.value)
    }

    @Test
    fun nonFiniteTelemetryDoesNotPermanentlyPoisonAutomaticRecovery() {
        for (invalid in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            for (sample in listOf(metrics(invalid), metrics(10.0, invalid))) {
                val (controller, _) = capturingController()
                repeat(3) { controller.updateMetrics(metrics(300.0, 0.2)) }
                assertEquals(AdaptiveQualityLevel.CRITICAL, controller.level.value)
                controller.updateMetrics(sample)
                repeat(100) { controller.updateMetrics(metrics(10.0)) }
                assertEquals(AdaptiveQualityLevel.EXCELLENT, controller.level.value, "Recovery after $sample")
            }
        }
    }

    @Test
    fun unavailableTelemetryDoesNotTriggerAQualityDowngrade() {
        val (controller, emitted) = capturingController()
        controller.updateMetrics(metrics(Double.NaN))
        controller.updateMetrics(metrics(10.0, Double.POSITIVE_INFINITY))
        assertEquals(AdaptiveQualityLevel.EXCELLENT, controller.level.value)
        assertTrue(emitted.isEmpty())
    }
}
