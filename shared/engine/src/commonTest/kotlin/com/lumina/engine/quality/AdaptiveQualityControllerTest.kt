package com.lumina.engine.quality

import com.lumina.domain.model.StreamMetrics
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AdaptiveQualityControllerTest {
    private data class EmittedConfig(val bitrateKbps: Int, val maxFps: Int, val maxWidth: Int, val maxHeight: Int)

    /** Controller whose [onConfigChange] captures every emission. */
    private fun capturingController(preset: QualityPreset = QualityPreset.AUTO, emitted: MutableList<EmittedConfig> = mutableListOf()) =
        Pair(
            AdaptiveQualityController(
                onConfigChange = { bitrate, fps, w, h ->
                    emitted.add(EmittedConfig(bitrate, fps, w, h))
                },
                initialPreset = preset,
            ),
            emitted,
        )

    private fun metrics(latencyMs: Double, packetLoss: Double = 0.0) = StreamMetrics(latencyMs = latencyMs, packetLoss = packetLoss)

    private fun configOf(level: AdaptiveQualityLevel) = EmittedConfig(level.bitrateKbps, level.maxFps, level.width, level.height)

    @Test
    fun startsAtPresetCapAndEmitsNothingUntilConditionsChange() {
        val (controller, emitted) = capturingController()
        // AUTO cap is EXCELLENT; no metrics yet, so nothing is emitted.
        assertEquals(AdaptiveQualityLevel.EXCELLENT, controller.level.value)
        assertTrue(emitted.isEmpty())
    }

    @Test
    fun highLatencyTriggersImmediateStepDown() {
        val (controller, emitted) = capturingController()

        // A single badly-degraded sample must step down immediately (here to POOR).
        controller.updateMetrics(metrics(latencyMs = 200.0))

        assertEquals(AdaptiveQualityLevel.POOR, controller.level.value)
        assertEquals(listOf(configOf(AdaptiveQualityLevel.POOR)), emitted)
    }

    @Test
    fun extremeLatencyStepsDownToCritical() {
        val (controller, emitted) = capturingController()

        controller.updateMetrics(metrics(latencyMs = 400.0))

        assertEquals(AdaptiveQualityLevel.CRITICAL, controller.level.value)
        assertEquals(listOf(configOf(AdaptiveQualityLevel.CRITICAL)), emitted)
    }

    @Test
    fun highPacketLossTriggersStepDown() {
        val (controller, emitted) = capturingController()

        // 8% loss clears FAIR (<5%) and POOR (<10%) but not better, hence POOR.
        controller.updateMetrics(metrics(latencyMs = 10.0, packetLoss = 0.08))

        assertEquals(AdaptiveQualityLevel.POOR, controller.level.value)
        assertEquals(listOf(configOf(AdaptiveQualityLevel.POOR)), emitted)
    }

    @Test
    fun stepDownCanSkipMultipleRungs() {
        val (controller, emitted) = capturingController()

        controller.updateMetrics(metrics(latencyMs = 300.0, packetLoss = 0.20))

        // Directly from EXCELLENT to CRITICAL in one sample.
        assertEquals(AdaptiveQualityLevel.CRITICAL, controller.level.value)
        assertEquals(listOf(configOf(AdaptiveQualityLevel.CRITICAL)), emitted)
    }

    @Test
    fun recoveryRequiresSustainedGoodMetricsNotASingleGoodSample() {
        val (controller, emitted) = capturingController()

        // Degrade to POOR.
        controller.updateMetrics(metrics(latencyMs = 200.0))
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

        controller.updateMetrics(metrics(latencyMs = 300.0, packetLoss = 0.20))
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
        controller.updateMetrics(metrics(latencyMs = 200.0))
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
        controller.updateMetrics(metrics(latencyMs = 300.0, packetLoss = 0.20)) // ignored while frozen
        assertEquals(AdaptiveQualityLevel.EXCELLENT, controller.level.value)

        controller.setPreset(QualityPreset.AUTO) // adapt again
        controller.updateMetrics(metrics(latencyMs = 300.0, packetLoss = 0.20)) // now reacts
        assertEquals(AdaptiveQualityLevel.CRITICAL, controller.level.value)
    }

    @Test
    fun boundaryExactlyAtLatencyThresholdFallsToNextRung() {
        // Strict `<`: exactly 30ms does NOT clear EXCELLENT (needs <30) -> GOOD.
        val (atThirty, e1) = capturingController()
        atThirty.updateMetrics(metrics(latencyMs = 30.0))
        assertEquals(AdaptiveQualityLevel.GOOD, atThirty.level.value)
        assertEquals(listOf(configOf(AdaptiveQualityLevel.GOOD)), e1)

        // Just under clears EXCELLENT -> no step down from the cap.
        val (justUnder, e2) = capturingController()
        justUnder.updateMetrics(metrics(latencyMs = 29.999))
        assertEquals(AdaptiveQualityLevel.EXCELLENT, justUnder.level.value)
        assertTrue(e2.isEmpty())

        // Exactly 60 -> GOOD fails (<60) -> FAIR.
        val (atSixty, _) = capturingController()
        atSixty.updateMetrics(metrics(latencyMs = 60.0))
        assertEquals(AdaptiveQualityLevel.FAIR, atSixty.level.value)

        // Exactly 120 -> FAIR fails (<120) -> POOR.
        val (at120, _) = capturingController()
        at120.updateMetrics(metrics(latencyMs = 120.0))
        assertEquals(AdaptiveQualityLevel.POOR, at120.level.value)

        // Exactly 250 -> POOR fails (<250) -> CRITICAL.
        val (at250, _) = capturingController()
        at250.updateMetrics(metrics(latencyMs = 250.0))
        assertEquals(AdaptiveQualityLevel.CRITICAL, at250.level.value)

        // Just under 250 still clears POOR.
        val (justUnder250, _) = capturingController()
        justUnder250.updateMetrics(metrics(latencyMs = 249.999))
        assertEquals(AdaptiveQualityLevel.POOR, justUnder250.level.value)
    }

    @Test
    fun boundaryExactlyAtPacketLossThresholdFallsToNextRung() {
        // Exactly 1% (0.01) does NOT clear EXCELLENT (needs <0.01) -> GOOD.
        val (controller, emitted) = capturingController()
        controller.updateMetrics(metrics(latencyMs = 10.0, packetLoss = 0.01))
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
                controller.updateMetrics(metrics(300.0, 0.2))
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
