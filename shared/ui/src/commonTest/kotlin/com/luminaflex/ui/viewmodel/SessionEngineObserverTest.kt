package com.luminaflex.ui.viewmodel

import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.StreamMetrics
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.model.ViewportPreset
import com.luminaflex.engine.protocol.AudioFrame
import com.luminaflex.engine.protocol.ClipboardPayload
import com.luminaflex.engine.protocol.FileTransferHandle
import com.luminaflex.engine.protocol.FileTransferRequest
import com.luminaflex.engine.protocol.InputEvent
import com.luminaflex.engine.protocol.ProtocolEngine
import com.luminaflex.engine.protocol.VideoFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

class SessionEngineObserverTest {
    @Test
    fun stoppedObserverCannotPublishFromOldEngine() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val oldEngine = FakeProtocolEngine(initialFps = 10.0)
        val newEngine = FakeProtocolEngine(initialFps = 20.0)
        val received = mutableListOf<Double>()
        val observer =
            SessionEngineObserver(
                scope = scope,
                onFrameCaptured = { _, _ -> },
                onMetrics = { received += it.fps },
                onFrame = { _, _, _ -> },
                onDisplays = {},
                onClipboardPreview = { _, _ -> },
                onFileTransfer = { _, _ -> },
                onCollabCursor = {},
                onClipboardSyncActive = {},
                onRemoteAudio = {},
                onChat = {},
            )

        try {
            observer.observe(oldEngine) { ViewportPreset.Full }
            awaitMetrics(received, 10.0)

            observer.observe(newEngine) { ViewportPreset.Full }
            awaitMetrics(received, 20.0)
            val countAfterReplacement = received.size

            oldEngine.metrics.value = StreamMetrics(fps = 99.0)
            delay(75)

            assertEquals(countAfterReplacement, received.size)
            assertEquals(20.0, received.last())
        } finally {
            observer.stopObserving()
            scope.cancel()
        }
    }

    private suspend fun awaitMetrics(received: List<Double>, expected: Double) {
        withTimeout(1_000) {
            while (received.lastOrNull() != expected) delay(10)
        }
    }

    private class FakeProtocolEngine(initialFps: Double) : ProtocolEngine {
        override val transport: TransportType = TransportType.QUIC
        override val isConnected: Boolean = true
        val metrics = MutableStateFlow(StreamMetrics(fps = initialFps))
        private val frames = MutableSharedFlow<VideoFrame>()

        override suspend fun connect(session: NegotiatedSession): Result<Unit> = Result.success(Unit)

        override suspend fun disconnect(): Result<Unit> = Result.success(Unit)

        override fun observeVideoFrames(): Flow<VideoFrame> = frames

        override fun observeMetrics(): Flow<StreamMetrics> = metrics

        override suspend fun sendInputEvent(event: InputEvent): Result<Unit> = Result.success(Unit)

        override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> = Result.success(Unit)

        override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> =
            Result.success(FileTransferHandle(id = "test", totalBytes = 0))

        override suspend fun startAudio(): Result<Unit> = Result.success(Unit)

        override suspend fun stopAudio(): Result<Unit> = Result.success(Unit)

        override suspend fun sendAudioFrame(frame: AudioFrame): Result<Unit> = Result.success(Unit)
    }
}
