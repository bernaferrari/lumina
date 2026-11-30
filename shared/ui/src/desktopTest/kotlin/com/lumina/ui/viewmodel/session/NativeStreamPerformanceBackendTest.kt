package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.TransportType
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionStreamPerformance
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

@OptIn(ExperimentalCoroutinesApi::class)
class NativeStreamPerformanceBackendTest {
    private class Engine : ProtocolEngine {
        var performance = DesktopCompanionStreamPerformance(listOf("cpu", "gpu"), "cpu", 3, 1920, 1080, 60, 12_000, 1_000, 10, 100, 500)
        val actions = mutableListOf<DesktopCompanionAction>()
        override val transport = TransportType.QUIC
        override val isConnected = true
        override suspend fun connect(session: NegotiatedSession) = Result.success(Unit)
        override suspend fun disconnect() = Result.success(Unit)
        override fun observeVideoFrames() = emptyFlow<com.lumina.engine.protocol.VideoFrame>()
        override fun observeMetrics() = emptyFlow<com.lumina.domain.model.StreamMetrics>()
        override suspend fun sendInputEvent(event: InputEvent) = Result.success(Unit)
        override suspend fun sendClipboard(data: com.lumina.engine.protocol.ClipboardPayload) = Result.success(Unit)
        override suspend fun requestFileTransfer(request: com.lumina.engine.protocol.FileTransferRequest) =
            Result.failure<com.lumina.engine.protocol.FileTransferHandle>(IllegalStateException("Unused"))
        override suspend fun startAudio() = Result.success(Unit)
        override suspend fun stopAudio() = Result.success(Unit)
        override suspend fun sendAudioFrame(frame: com.lumina.engine.protocol.AudioFrame) = Result.success(Unit)
        override suspend fun fetchDesktopCompanion(): Result<DesktopCompanionSnapshot> = error("Comparison must not assemble the desktop")
        override suspend fun fetchStreamPerformance() = Result.success(performance)
        override suspend fun invokeDesktopAction(action: DesktopCompanionAction): Result<DesktopCompanionSnapshot> {
            actions += action
            return Result.success(snapshot())
        }
        private fun snapshot() = DesktopCompanionSnapshot(1, true, videoEnabled = true, streamPerformance = performance)
    }

    @Test fun acceptedRequestWaitsForNewGenerationEvenForSameMode() = runTest {
        val engine = Engine()
        val backend = NativeStreamPerformanceBackend({ engine }, { true })
        val config = backend.capabilities().config
        val request = async { backend.configure(config) }
        runCurrent()
        assertFalse(request.isCompleted, "Accepted is not an applied encoder acknowledgement")
        assertEquals("encoder_mode", engine.actions.single().type)
        engine.performance = engine.performance.copy(generation = 4)
        advanceTimeBy(100)
        runCurrent()
        assertEquals(4L, request.await())
    }

    @Test fun configureFailsCleanlyWhenHostNeverAppliesTheRequestedEncoder() = runTest {
        val engine = Engine()
        val backend = NativeStreamPerformanceBackend({ engine }, { true }, configureTimeoutMs = 300)
        val config = backend.capabilities().config.copy(mode = "gpu")

        val request = async { runCatching { backend.configure(config) } }
        advanceUntilIdle()

        val failure = request.await().exceptionOrNull()
        assertEquals(
            "Timed out waiting for the computer to apply the GPU encoder.",
            failure?.message,
        )
    }

    @Test fun failurePreservesOriginalModeAndConnectionReplacementCannotReceiveRestore() = runTest {
        var engine: ProtocolEngine = Engine()
        val originalEngine = engine as Engine
        val backend = NativeStreamPerformanceBackend({ engine }, { true })
        val config = backend.capabilities().config
        originalEngine.performance = originalEngine.performance.copy(error = "GPU initialization failed")
        assertFailsWith<IllegalStateException> { backend.configure(config.copy(mode = "gpu")) }
        assertEquals("cpu", originalEngine.performance.mode)
        val replacement = Engine()
        engine = replacement
        assertFailsWith<IllegalStateException> { backend.configure(config) }
        assertEquals(0, replacement.actions.size)
    }

    @Test fun missingControlRefusesWithoutAnyMutation() = runTest {
        val engine = Engine()
        val backend = NativeStreamPerformanceBackend({ engine }, { false })
        assertFailsWith<IllegalStateException> { backend.capabilities() }
        assertEquals(0, engine.actions.size)
    }
}
