package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.Capability
import com.lumina.domain.model.Resolution
import com.lumina.domain.model.StreamMetrics
import com.lumina.engine.quality.QualityPreset
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.orbitContainer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SessionAdaptiveQualityTest {
    private class Host(scope: CoroutineScope) : OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect> {
        override val container = scope.orbitContainer<SessionUiState, SessionSideEffect>(SessionUiState())
    }

    @Test fun transientRttBurstsNeverReachTheStreamConfigDelivery() = runTest {
        val host = Host(backgroundScope)
        val runtime = SessionRuntime(backgroundScope, SessionRemoteIo())
        val engine = RecordingEngine()
        checkNotNull(runtime.claimEngine(engine) { true })
        val quality = SessionAdaptiveQuality(host, runtime, nowMillis = { testScheduler.currentTime }, comparisonBusy = { false })
        try {
            quality.setup(engine, Capability(), adaptiveEnabled = true, lockFrameRate = true)
            repeat(3) {
                repeat(12) {
                    quality.updateMetrics(StreamMetrics(latencyMs = 4.0))
                    advanceTimeBy(500)
                }
                quality.updateMetrics(StreamMetrics(latencyMs = 75.0))
                runCurrent()
                advanceTimeBy(500)
                quality.updateMetrics(StreamMetrics(latencyMs = 4.0))
                runCurrent()
            }
            assertTrue(engine.configs.isEmpty(), "Transient RTT must not reconfigure the live desktop: ${engine.configs}")
        } finally {
            quality.stop()
            runtime.scope.cancel()
        }
    }

    @Test fun sustainedCongestionAdaptsOnceAndPreservesTheLockedFrameRate() = runTest {
        val host = Host(backgroundScope)
        val runtime = SessionRuntime(backgroundScope, SessionRemoteIo())
        val engine = RecordingEngine()
        checkNotNull(runtime.claimEngine(engine) { true })
        val quality = SessionAdaptiveQuality(host, runtime, nowMillis = { testScheduler.currentTime }, comparisonBusy = { false })
        try {
            val ceiling = Capability(maxFps = 60, maxResolution = Resolution.HD_1080P)
            quality.setup(engine, ceiling, adaptiveEnabled = true, lockFrameRate = true)
            repeat(5) {
                quality.updateMetrics(StreamMetrics(latencyMs = 80.0))
                advanceTimeBy(500)
            }
            runCurrent()
            assertEquals(listOf(SessionStreamConfig(1280, 720, 4_000, 60, "SRGB")), engine.configs)
            repeat(12) {
                quality.updateMetrics(StreamMetrics(latencyMs = 4.0))
                advanceTimeBy(500)
            }
            runCurrent()
            assertEquals(1, engine.configs.size, "Recovery must not undo the change after a short healthy burst")
        } finally {
            quality.stop()
            runtime.scope.cancel()
        }
    }

    @Test fun manuallySelectedQualitySurvivesReconnectAndIgnoresCongestion() = runTest {
        val host = Host(backgroundScope)
        val runtime = SessionRuntime(backgroundScope, SessionRemoteIo())
        val engine = RecordingEngine()
        checkNotNull(runtime.claimEngine(engine) { true })
        val quality = SessionAdaptiveQuality(host, runtime, nowMillis = { testScheduler.currentTime }, comparisonBusy = { false })
        try {
            val ceiling = Capability(maxFps = 60, maxResolution = Resolution.HD_1080P)
            quality.setup(engine, ceiling, adaptiveEnabled = true, lockFrameRate = true)
            quality.setPreset(QualityPreset.QUALITY).join()
            quality.stop()
            quality.setup(engine, ceiling, adaptiveEnabled = true, lockFrameRate = true)
            runCurrent()
            repeat(30) {
                quality.updateMetrics(StreamMetrics(latencyMs = 200.0))
                advanceTimeBy(1_000)
            }
            runCurrent()
            assertEquals(QualityPreset.QUALITY, quality.preset.value)
            assertEquals(listOf(SessionStreamConfig(1920, 1080, 12_000, 60, "SRGB")), engine.configs)
        } finally {
            quality.stop()
            runtime.scope.cancel()
        }
    }

    @Test fun switchingPresetUpdatesTheLabelEvenWhenResolutionAndQualityRungStayTheSame() = runTest {
        val host = Host(backgroundScope)
        val runtime = SessionRuntime(backgroundScope, SessionRemoteIo())
        val engine = SessionFeatureTestEngine()
        checkNotNull(runtime.claimEngine(engine) { true })
        val quality = SessionAdaptiveQuality(host, runtime, nowMillis = { testScheduler.currentTime }, comparisonBusy = { false })
        try {
            quality.setup(engine, Capability(), adaptiveEnabled = true, lockFrameRate = false)
            // Await the initial mode intent, rather than racing the Orbit label collector.
            quality.setPreset(QualityPreset.AUTO).join()
            runCurrent()
            val automatic = host.container.stateFlow.value.performance.streamQualityLabel
            quality.setPreset(QualityPreset.QUALITY).join()
            runCurrent()
            val manual = host.container.stateFlow.value.performance.streamQualityLabel
            assertNotEquals(automatic, manual, "Choosing Quality must not leave an Auto label")
            quality.setPreset(QualityPreset.AUTO).join()
            runCurrent()
            assertEquals(automatic, host.container.stateFlow.value.performance.streamQualityLabel)
        } finally {
            quality.stop()
            runtime.scope.cancel()
        }
    }

    private class RecordingEngine : SessionFeatureTestEngine() {
        val configs = mutableListOf<SessionStreamConfig>()

        override suspend fun sendStreamConfig(
            maxWidth: Int,
            maxHeight: Int,
            bitrateKbps: Int,
            maxFps: Int,
            colorSpace: String,
        ): Result<Unit> {
            configs += SessionStreamConfig(maxWidth, maxHeight, bitrateKbps, maxFps, colorSpace)
            return Result.success(Unit)
        }
    }
}
