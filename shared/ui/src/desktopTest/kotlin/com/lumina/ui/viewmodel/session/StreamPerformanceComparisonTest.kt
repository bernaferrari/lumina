package com.lumina.ui.viewmodel.session

import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_restore_previous_mode
import com.lumina.ui.res.msg_the_test_couldn_t_finish_try
import com.lumina.ui.res.msg_this_mode_couldn_t_be_tested
import com.lumina.ui.text.assertText
import com.lumina.ui.text.describe
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class StreamPerformanceComparisonTest {
    private class Backend(val scope: TestScope) : StreamPerformanceBackend {
        val original = StreamPerformanceConfig("cpu", 1920, 1080, 60, 12_000)
        val configurations = mutableListOf<StreamPerformanceConfig>()
        var current = original
        var generation = 1L
        var failGpu = false
        var failRestore = false
        var frozen = false
        var configureDelay = 0L
        val activity = mutableListOf<String>()
        var failActivityCleanup = false
        override suspend fun beginActivity() {
            activity += "start"
        }
        override suspend fun endActivity() {
            activity += "stop"
            if (failActivityCleanup) error("Activity cleanup refused")
        }
        override suspend fun capabilities() = StreamPerformanceCapabilities(
            original,
            listOf(StreamPerformanceMode("cpu", verbatim("CPU")), StreamPerformanceMode("gpu", verbatim("GPU"))),
        )
        override suspend fun configure(config: StreamPerformanceConfig): Long {
            configurations += config
            delay(configureDelay)
            if (failGpu && config.mode == "gpu") error("GPU unavailable")
            if (failRestore && configurations.size >= 3 && config == original) error("Host offline")
            current = config
            return ++generation
        }
        override suspend fun sample(): StreamPerformanceSample {
            val time = if (frozen) 0 else scope.testScheduler.currentTime
            val frames = time * 60 / 1_000
            val msPerFrame = if (current.mode == "cpu") 8 else 4
            return StreamPerformanceSample(current.mode, generation, time * 1_000, frames, time * 1_500, frames * msPerFrame * 1_000)
        }
    }

    @Test fun realCounterDeltasExcludeWarmupAndRestoreBeforeChoosing() = runTest {
        val backend = Backend(this)
        val comparison = StreamPerformanceComparison(this, backend)
        comparison.start()
        advanceUntilIdle()
        assertEquals(StreamPerformancePhase.Ready, comparison.state.value.phase)
        assertEquals(backend.original, backend.current)
        assertEquals(listOf("start", "stop"), backend.activity)
        assertEquals(listOf("cpu", "gpu", "cpu"), backend.configurations.map { it.mode })
        assertTrue(backend.configurations.all { it.copy(mode = "cpu") == backend.original })
        val results = comparison.state.value.results
        assertEquals(listOf(8.0, 4.0), results.map { it.encodeMs })
        assertEquals(listOf(60.0, 60.0), results.map { it.framesPerSecond })
        assertEquals(listOf(7_500_000L, 7_500_000L), results.map { it.videoBytes })
        assertEquals(listOf(5.0, 5.0), results.map { it.durationSeconds })
        comparison.apply("gpu")
        advanceUntilIdle()
        assertEquals(StreamPerformancePhase.Applied, comparison.state.value.phase)
        assertEquals("gpu", backend.current.mode)
    }

    @Test fun cancellationRestoresBeforePublishingCancelledAndCannotApplyPartialResult() = runTest {
        val backend = Backend(this)
        val comparison = StreamPerformanceComparison(this, backend)
        comparison.start()
        runCurrent()
        advanceTimeBy(7_000)
        runCurrent()
        assertEquals("gpu", backend.current.mode)
        comparison.cancel()
        advanceUntilIdle()
        assertEquals(StreamPerformancePhase.Cancelled, comparison.state.value.phase)
        assertEquals(listOf("start", "stop"), backend.activity)
        assertEquals(backend.original, backend.current)
        val previousRequests = backend.configurations.size
        comparison.apply("cpu")
        advanceUntilIdle()
        assertEquals(previousRequests, backend.configurations.size)
    }

    @Test fun rejectedModeHasNoFabricatedMeasurementsAndOriginalStillRestores() = runTest {
        val backend = Backend(this).apply { failGpu = true }
        val comparison = StreamPerformanceComparison(this, backend)
        comparison.start()
        advanceUntilIdle()
        val failed = comparison.state.value.results.last()
        assertText(Res.string.msg_this_mode_couldn_t_be_tested, failed.error)
        assertEquals(listOf(verbatim("GPU unavailable")), failed.errorDetails)
        assertEquals(null, failed.encodeMs)
        assertEquals(null, failed.videoBytes)
        assertEquals(backend.original, backend.current)
        val count = backend.configurations.size
        comparison.apply("gpu")
        advanceUntilIdle()
        assertEquals(count, backend.configurations.size)
    }

    @Test fun failedRestoreIsVisibleAndNeverOffersApply() = runTest {
        val backend = Backend(this).apply { failRestore = true }
        val comparison = StreamPerformanceComparison(this, backend)
        comparison.start()
        advanceUntilIdle()
        assertEquals(StreamPerformancePhase.Failed, comparison.state.value.phase)
        assertText(Res.string.msg_the_test_couldn_t_finish_try, comparison.state.value.error)
        assertTrue(comparison.state.value.errorDetails.any { it.describe().contains("Host offline") })
        assertEquals("gpu", backend.current.mode)
        val count = backend.configurations.size
        comparison.apply("cpu")
        advanceUntilIdle()
        assertEquals(count, backend.configurations.size)
    }

    @Test fun staticDesktopDoesNotInventSpeedOrDataResults() = runTest {
        val backend = Backend(this).apply { frozen = true }
        val comparison = StreamPerformanceComparison(this, backend)
        comparison.start()
        advanceUntilIdle()
        assertTrue(comparison.state.value.results.all { it.encodeMs == null && it.videoBytes == null && it.error != null })
        assertEquals(backend.original, backend.current)
    }

    @Test fun transitionTimeoutIsFailureAndStillRestores() = runTest {
        val backend = Backend(this).apply { configureDelay = 6_000 }
        val comparison = StreamPerformanceComparison(this, backend)
        comparison.start()
        advanceUntilIdle()
        assertEquals(StreamPerformancePhase.Failed, comparison.state.value.phase)
        assertNotNull(comparison.state.value.error)
        assertText(Res.string.msg_the_test_couldn_t_finish_try, comparison.state.value.error)
        assertFalse(comparison.state.value.error.describe().contains("5000"))
        assertTrue(comparison.state.value.errorDetails.any { it.describe().contains("timed out", ignoreCase = true) })
    }

    @Test fun activityCleanupFailureRemainsVisibleEvenAfterSuccessfulRestore() = runTest {
        val backend = Backend(this).apply { failActivityCleanup = true }
        val comparison = StreamPerformanceComparison(this, backend)
        comparison.start()
        advanceUntilIdle()
        assertEquals(backend.original, backend.current)
        assertEquals(StreamPerformancePhase.Failed, comparison.state.value.phase)
        assertText(Res.string.msg_the_test_couldn_t_finish_try, comparison.state.value.error)
        assertTrue(comparison.state.value.errorDetails.any { it.describe().contains("Activity cleanup refused") })
    }

    @Test fun initialActivityFailureSurvivesFailedRestoreInDiagnostics() = runTest {
        val backend = Backend(this)
        val failingBackend = object : StreamPerformanceBackend by backend {
            override suspend fun beginActivity() {
                backend.beginActivity()
                error("Activity start refused")
            }
            override suspend fun configure(config: StreamPerformanceConfig): Long = error("Restore refused")
        }
        val comparison = StreamPerformanceComparison(this, failingBackend)
        comparison.start()
        advanceUntilIdle()
        assertEquals(StreamPerformancePhase.Failed, comparison.state.value.phase)
        assertText(Res.string.msg_the_test_couldn_t_finish_try, comparison.state.value.error)
        assertEquals(
            listOf(verbatim("Activity start refused"), uiText(Res.string.msg_restore_previous_mode, verbatim("Restore refused"))),
            comparison.state.value.errorDetails,
        )
        assertEquals(listOf("start", "stop"), backend.activity)
        assertTrue(comparison.state.value.results.isEmpty())
    }
}
