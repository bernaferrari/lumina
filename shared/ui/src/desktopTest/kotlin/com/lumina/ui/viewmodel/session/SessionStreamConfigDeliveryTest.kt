package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportType
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.DeniedProtocolOperation
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.UnsupportedProtocolOperation
import com.lumina.engine.protocol.VideoFrame
import com.lumina.engine.quality.AdaptiveQualityController
import com.lumina.engine.quality.AdaptiveQualityLevel
import com.lumina.engine.rust.FfiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SessionStreamConfigDeliveryTest {
    private val small = SessionStreamConfig(640, 360, 500, 10, "SRGB")
    private val medium = SessionStreamConfig(1280, 720, 4_000, 30, "SRGB")
    private val sharp = SessionStreamConfig(1920, 1080, 12_000, 60, "SRGB")

    @Test fun finalSmartUpgradeRetriesWithoutAnotherLevelChange() = runTest {
        val engine = Engine { testScheduler.currentTime }
        var upgradeFailures = 1
        engine.send = { config ->
            if (config == sharp && upgradeFailures-- > 0) Result.failure(FfiException("Timed out", "Timeout")) else Result.success(Unit)
        }
        val delivery = SessionStreamConfigDelivery(backgroundScope, engine, { true })
        var metricsTime = 0L
        val controller =
            AdaptiveQualityController(
                nowMillis = { metricsTime.also { metricsTime += 1_000 } },
                onConfigChange = { bitrate, fps, width, height ->
                    delivery.request(SessionStreamConfig(width, height, bitrate, fps, "SRGB"))
                },
            )
        try {
            repeat(3) { controller.updateMetrics(StreamMetrics(latencyMs = 300.0, packetLoss = 0.20)) }
            runCurrent()
            assertEquals(small, engine.applied)
            repeat(60) { controller.updateMetrics(StreamMetrics(latencyMs = 10.0, packetLoss = 0.0)) }
            runCurrent()
            assertEquals(AdaptiveQualityLevel.EXCELLENT, controller.level.value)
            assertTrue(engine.applied != sharp, "The failed final request has not upgraded the host")
            val afterFailedUpgrade = engine.calls.size
            advanceTimeBy(499)
            runCurrent()
            assertEquals(afterFailedUpgrade, engine.calls.size, "A transient failure must not spin")
            advanceTimeBy(1)
            runCurrent()
            assertEquals(sharp, engine.applied, "Retry must recover without another controller rung change")
            assertEquals(afterFailedUpgrade + 1, engine.calls.size)
            repeat(20) { delivery.request(sharp) }
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(afterFailedUpgrade + 1, engine.calls.size, "Identical successful requests must not flood the control stream")
        } finally {
            delivery.retire()
        }
    }

    @Test fun newerDesiredConfigSupersedesFailedConfigImmediately() = runTest {
        val engine = Engine { testScheduler.currentTime }
        engine.send =
            { config -> if (config == small) Result.failure(FfiException("Transport error", "Transport")) else Result.success(Unit) }
        val delivery = SessionStreamConfigDelivery(backgroundScope, engine, { true })
        try {
            delivery.request(small)
            runCurrent()
            delivery.request(sharp)
            runCurrent()
            assertEquals(sharp, engine.applied)
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(listOf(small, sharp), engine.calls.map { it.config }, "An obsolete failed request must not return later")
        } finally {
            delivery.retire()
        }
    }

    @Test fun inFlightRequestsSerializeAndConflateToTheLatestChoice() = runTest {
        val engine = Engine { testScheduler.currentTime }
        val finishOld = CompletableDeferred<Unit>()
        engine.send = { config ->
            if (config == small) withContext(NonCancellable) { finishOld.await() }
            Result.success(Unit)
        }
        val delivery = SessionStreamConfigDelivery(backgroundScope, engine, { true })
        try {
            delivery.request(small)
            runCurrent()
            delivery.request(medium)
            delivery.request(sharp)
            runCurrent()
            assertEquals(1, engine.calls.size, "An entered native send must finish before its replacement starts")
            finishOld.complete(Unit)
            runCurrent()
            assertEquals(listOf(small, sharp), engine.calls.map { it.config })
            assertEquals(1, engine.maxConcurrent)
            assertEquals(sharp, engine.applied)
        } finally {
            finishOld.complete(Unit)
            delivery.retire()
        }
    }

    @Test fun retiringSessionRejectsQueuedRequestsAndLateFailureCannotRetry() = runTest {
        val oldEngine = Engine { testScheduler.currentTime }
        val newEngine = Engine { testScheduler.currentTime }
        var current: ProtocolEngine = oldEngine
        val finishOld = CompletableDeferred<Unit>()
        oldEngine.send = {
            withContext(NonCancellable) { finishOld.await() }
            Result.failure(FfiException("Transport error", "Transport"))
        }
        val oldDelivery = SessionStreamConfigDelivery(backgroundScope, oldEngine, { current === oldEngine })
        val newDelivery = SessionStreamConfigDelivery(backgroundScope, newEngine, { current === newEngine })
        try {
            oldDelivery.request(small)
            runCurrent()
            oldDelivery.retire()
            current = newEngine
            newDelivery.request(sharp)
            runCurrent()
            oldDelivery.request(medium)
            finishOld.complete(Unit)
            runCurrent()
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(listOf(small), oldEngine.calls.map { it.config }, "Retirement must reject requests and old failure retries")
            assertEquals(listOf(sharp), newEngine.calls.map { it.config })
            assertEquals(sharp, newEngine.applied, "Late old completion must not affect the replacement")
        } finally {
            finishOld.complete(Unit)
            oldDelivery.retire()
            newDelivery.retire()
        }
    }

    @Test fun changedGenerationCannotReceiveAQueuedOldSessionRequest() = runTest {
        val engine = Engine { testScheduler.currentTime }
        val delivery = SessionStreamConfigDelivery(backgroundScope, engine, { true })
        try {
            delivery.request(small)
            engine.generation++
            runCurrent()
            assertTrue(engine.calls.isEmpty(), "A reused adapter’s new generation does not own the old request")
        } finally {
            delivery.retire()
        }
    }

    @Test fun transportRetriesArePacedAndCappedThenStopAfterSuccess() = runTest {
        val engine = Engine { testScheduler.currentTime }
        var failures = 6
        engine.send = { if (failures-- > 0) Result.failure(FfiException("Transport error", "Transport")) else Result.success(Unit) }
        val delivery = SessionStreamConfigDelivery(backgroundScope, engine, { true })
        try {
            delivery.request(sharp)
            runCurrent()
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(listOf(0L, 500L, 1_500L, 3_500L, 7_500L, 15_500L, 23_500L), engine.calls.map { it.atMs })
            assertEquals(sharp, engine.applied)
        } finally {
            delivery.retire()
        }
    }

    @Test fun explicitRefusalsAndCancellationDoNotRetry() = runTest {
        val failures = listOf(
            UnsupportedProtocolOperation("Not supported"),
            DeniedProtocolOperation("Not allowed"),
            FfiException("Authentication failed", "AuthFailed"),
            FfiException("Codec rejected", "NegotiationFailed"),
            FfiException("Invalid input", "InvalidInput"),
            CancellationException("Session ended"),
        )
        for (failure in failures) {
            val engine = Engine { testScheduler.currentTime }
            engine.send = { Result.failure(failure) }
            val delivery = SessionStreamConfigDelivery(backgroundScope, engine, { true })
            try {
                delivery.request(sharp)
                runCurrent()
                advanceTimeBy(60_000)
                runCurrent()
                assertEquals(1, engine.calls.size, "Explicit rejection/cancellation must not be retried: ${failure::class.simpleName}")
            } finally {
                delivery.retire()
            }
        }
    }

    @Test fun comparisonPausesPendingDeliveryAndResumesItsLatestChoice() = runTest {
        val engine = Engine { testScheduler.currentTime }
        var paused = true
        val delivery = SessionStreamConfigDelivery(backgroundScope, engine, { true }, { paused })
        try {
            delivery.request(small)
            runCurrent()
            advanceTimeBy(1_000)
            delivery.request(sharp)
            runCurrent()
            assertTrue(engine.calls.isEmpty(), "A comparison must retain its fixed picture settings")
            paused = false
            advanceTimeBy(500)
            runCurrent()
            assertEquals(listOf(sharp), engine.calls.map { it.config })
        } finally {
            delivery.retire()
        }
    }

    private data class Call(val config: SessionStreamConfig, val atMs: Long)

    private class Engine(private val now: () -> Long) : ProtocolEngine {
        override val transport = TransportType.QUIC
        override val isConnected = true
        var generation = 7L
        override val sessionGeneration: Long get() = generation
        var send: suspend (SessionStreamConfig) -> Result<Unit> = { Result.success(Unit) }
        val calls = mutableListOf<Call>()
        var applied: SessionStreamConfig? = null
        private var concurrent = 0
        var maxConcurrent = 0

        override suspend fun sendStreamConfig(
            maxWidth: Int,
            maxHeight: Int,
            bitrateKbps: Int,
            maxFps: Int,
            colorSpace: String,
        ): Result<Unit> {
            val config = SessionStreamConfig(maxWidth, maxHeight, bitrateKbps, maxFps, colorSpace)
            calls += Call(config, now())
            concurrent++
            maxConcurrent = maxOf(concurrent, maxConcurrent)
            return try {
                send(config).onSuccess { applied = config }
            } finally {
                concurrent--
            }
        }

        override fun observeVideoFrames() = emptyFlow<VideoFrame>()
        override fun observeMetrics() = emptyFlow<StreamMetrics>()
        override suspend fun connect(session: NegotiatedSession) = Result.success(Unit)
        override suspend fun disconnect() = Result.success(Unit)
        override suspend fun sendInputEvent(event: InputEvent) = Result.success(Unit)
        override suspend fun sendClipboard(data: ClipboardPayload) = Result.success(Unit)
        override suspend fun requestFileTransfer(request: FileTransferRequest) = Result.success(FileTransferHandle("test", 0))
        override suspend fun startAudio() = Result.success(Unit)
        override suspend fun stopAudio() = Result.success(Unit)
        override suspend fun sendAudioFrame(frame: AudioFrame) = Result.success(Unit)
    }
}
