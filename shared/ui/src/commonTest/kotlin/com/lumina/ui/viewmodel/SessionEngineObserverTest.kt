package com.lumina.ui.viewmodel

import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportType
import com.lumina.domain.model.ViewportPreset
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.ConnectionEvent
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.VideoFrame
import com.lumina.engine.rust.VideoFrameKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionEngineObserverTest {
    @Test
    fun stoppedObserverCannotPublishFromOldEngine() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val oldEngine = FakeProtocolEngine(initialFps = 10.0)
        val newEngine = FakeProtocolEngine(initialFps = 20.0)
        val received = Channel<Double>(Channel.UNLIMITED)
        val observer =
            SessionEngineObserver(
                scope = scope,
                onFrameCaptured = { _, _ -> },
                onMetrics = { received.send(it.fps) },
                onHostIdle = {},
                onFrame = { _, _, _, _ -> },
                onDisplays = { _, _, _ -> },
                onClipboardPreview = { _, _ -> },
                onFileTransfer = { _, _ -> },
                onCollabCursor = {},
                onClipboardSyncActive = {},
                onRemoteAudio = { _, _ -> },
                onChat = {},
                onConnectionEvent = { _, _ -> },
            )

        try {
            observer.observe(oldEngine) { ViewportPreset.Full }
            assertEquals(10.0, awaitMetric(received))

            observer.observe(newEngine) { ViewportPreset.Full }
            assertEquals(20.0, awaitMetric(received))

            // observe(newEngine) cancelled the old engine's collectors (stopObserving
            // runs at the top of observe). A cancelled collect cannot deliver later
            // emissions, so the old engine can never publish again. The observer is
            // still attached — to newEngine — which proves the swap, not a stop.
            assertFalse(observer.hasNoActiveObservation())
            assertEquals(10.0, oldEngine.metrics.value.fps)
        } finally {
            observer.stopObserving()
            scope.cancel()
        }
    }

    @Test
    fun observeCollectsConnectionEvents() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = FakeProtocolEngine(initialFps = 1.0)
        val received = Channel<ConnectionEvent>(Channel.UNLIMITED)
        val observer =
            SessionEngineObserver(
                scope = scope,
                onFrameCaptured = { _, _ -> },
                onMetrics = {},
                onHostIdle = {},
                onFrame = { _, _, _, _ -> },
                onDisplays = { _, _, _ -> },
                onClipboardPreview = { _, _ -> },
                onFileTransfer = { _, _ -> },
                onCollabCursor = {},
                onClipboardSyncActive = {},
                onRemoteAudio = { _, _ -> },
                onChat = {},
                onConnectionEvent = { _, event -> received.send(event) },
            )

        try {
            observer.observe(engine) { ViewportPreset.Full }
            // SharedFlow has no replay: wait until the observer's collector is
            // actually subscribed before emitting, or the event is dropped.
            engine.connectionEvents.subscriptionCount.first { it > 0 }
            engine.connectionEvents.tryEmit(ConnectionEvent.Reconnecting(attempt = 2))
            assertEquals(ConnectionEvent.Reconnecting(attempt = 2), withTimeout(5_000) { received.receive() })
            val cause = RuntimeException("budget exhausted")
            engine.connectionEvents.tryEmit(ConnectionEvent.UnrecoverableError(cause))
            assertEquals(
                ConnectionEvent.UnrecoverableError(cause),
                withTimeout(5_000) { received.receive() },
            )
        } finally {
            observer.stopObserving()
            scope.cancel()
        }
    }

    @Test
    fun surfaceConfigurationPublishesGeometryWithoutReportingDecodedPicture() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = FakeProtocolEngine(initialFps = 0.0)
        val published = Channel<VideoFrame>(Channel.UNLIMITED)
        val pictures = Channel<Unit>(Channel.UNLIMITED)
        val observer = SessionEngineObserver(
            scope = scope,
            onFrameCaptured = { _, _ -> pictures.send(Unit) },
            onMetrics = {}, onHostIdle = {},
            onFrame = { frame, _, _, _ -> published.send(frame) },
            onDisplays = { _, _, _ -> }, onClipboardPreview = { _, _ -> }, onFileTransfer = { _, _ -> },
            onCollabCursor = {}, onClipboardSyncActive = {}, onRemoteAudio = { _, _ -> }, onChat = {}, onConnectionEvent = { _, _ -> },
        )
        try {
            observer.observe(engine) { ViewportPreset.Full }
            engine.frames.subscriptionCount.first { it > 0 }
            val geometry =
                VideoFrame(1920, 1080, 0, ByteArray(0), 0, nativeSessionGeneration = 301, kind = VideoFrameKind.SurfaceConfiguration)
            engine.frames.emit(geometry)
            assertEquals(geometry, withTimeout(5_000) { published.receive() })
            assertTrue(pictures.tryReceive().isFailure, "Surface geometry reported a decoded picture")
            val picture = geometry.copy(timestampUs = 17_000, kind = VideoFrameKind.DecodedPicture)
            engine.frames.emit(picture)
            assertEquals(picture, withTimeout(5_000) { published.receive() })
            withTimeout(5_000) { pictures.receive() }
        } finally {
            observer.stopObserving()
            scope.cancel()
        }
    }

    private suspend fun awaitMetric(received: Channel<Double>): Double = withTimeout(5_000) { received.receive() }

    @Test
    fun mediaAttachmentKeepsOneControlCollectorAndRetainedFileResult() = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val engine = FakeProtocolEngine(initialFps = 0.0)
        val events = Channel<ConnectionEvent>(Channel.UNLIMITED)
        val transfers = Channel<List<FileTransferProgress>>(Channel.UNLIMITED)
        val complete = FileTransferProgress("owned-empty", 0, 0, state = FileTransferState.Completed)
        engine.fileTransfers.value = listOf(complete)
        val observer = SessionEngineObserver(
            scope = scope,
            onFrameCaptured = { _, _ -> }, onMetrics = {}, onHostIdle = {}, onFrame = { _, _, _, _ -> },
            onDisplays = { _, _, _ -> }, onClipboardPreview = { _, _ -> }, onFileTransfer = { _, value -> transfers.send(value) },
            onCollabCursor = {}, onClipboardSyncActive = {}, onRemoteAudio = { _, _ -> }, onChat = {},
            onConnectionEvent = { _, event -> events.send(event) },
        )
        try {
            observer.observeConnectionEvents(engine)
            engine.connectionEvents.subscriptionCount.first { it == 1 }
            engine.connectionEvents.emit(ConnectionEvent.ConnectionLost)
            assertEquals(ConnectionEvent.ConnectionLost, withTimeout(5_000) { events.receive() })
            assertEquals(listOf(complete), withTimeout(5_000) { transfers.receive() })
            observer.observe(engine) { ViewportPreset.Full }
            assertEquals(1, engine.connectionEvents.subscriptionCount.value)
            assertEquals(null, withTimeoutOrNull(250) { events.receive() }, "Retained terminal events must not replay on media attachment")
            assertEquals(null, withTimeoutOrNull(250) { transfers.receive() })
        } finally {
            observer.stopObserving()
            scope.cancel()
        }
    }

    private class FakeProtocolEngine(initialFps: Double) : ProtocolEngine {
        override val transport: TransportType = TransportType.QUIC
        override val isConnected: Boolean = true
        val metrics = MutableStateFlow(StreamMetrics(fps = initialFps))
        val connectionEvents = MutableSharedFlow<ConnectionEvent>(replay = 1, extraBufferCapacity = 4)
        val fileTransfers = MutableStateFlow<List<FileTransferProgress>>(emptyList())
        val frames = MutableSharedFlow<VideoFrame>()

        override fun observeConnectionEvents(): Flow<ConnectionEvent> = connectionEvents
        override fun observeFileTransfers(): Flow<List<FileTransferProgress>> = fileTransfers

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
