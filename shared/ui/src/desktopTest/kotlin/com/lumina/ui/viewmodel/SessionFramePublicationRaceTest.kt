package com.lumina.ui.viewmodel

import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.RemoteDisplay
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportType
import com.lumina.domain.model.ViewportPreset
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.VideoFrame
import com.lumina.ui.viewmodel.session.SessionDisplayController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.orbitContainer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionFramePublicationRaceTest {
    @Test fun retiredObserverCannotPublishAnAlreadyQueuedDisplayCatalog() = verifyDisplayOwnerChange("retire")

    @Test fun replacedEngineCannotReceiveAPreviouslyQueuedDisplayCatalog() = verifyDisplayOwnerChange("replace")

    @Test fun reusedEngineGenerationCannotReceiveAPreviouslyQueuedDisplayCatalog() = verifyDisplayOwnerChange("generation")

    private fun verifyDisplayOwnerChange(change: String) = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val engine = FrameEngine()
        val publication = SessionFramePublication()
        val host = object : OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect> {
            override val container = scope.orbitContainer<SessionUiState, SessionSideEffect>(SessionUiState())
        }
        var currentEngine: ProtocolEngine = engine
        val controller = SessionDisplayController(host) { currentEngine }
        val callbackEntered = CountDownLatch(1)
        val releaseCallback = CountDownLatch(1)
        val publicationFinished = CountDownLatch(1)
        val observer = SessionEngineObserver(
            scope = scope, framePublication = publication,
            onFrameCaptured = { _, _ -> }, onMetrics = {}, onHostIdle = {}, onFrame = { _, _, _, _ -> },
            onDisplays = { owner, displays, isCurrent ->
                callbackEntered.countDown()
                check(releaseCallback.await(5, TimeUnit.SECONDS))
                // Collector cancellation cannot recall a queued Orbit intent.
                controller.onDisplays(displays) { isCurrent() && currentEngine === owner }
                    .invokeOnCompletion { publicationFinished.countDown() }
            },
            onClipboardPreview = { _, _ -> }, onFileTransfer = { _, _ -> }, onRemoteAudio = { _, _ -> },
            onCollabCursor = {}, onClipboardSyncActive = {}, onChat = {}, onConnectionEvent = { _, _ -> },
        )
        try {
            observer.observe(engine) { ViewportPreset.Full }
            withTimeout(5_000) { engine.displays.subscriptionCount.first { it > 0 } }
            engine.displays.emit(listOf(RemoteDisplay(0, 1920, 1080, "Retired output")))
            assertTrue(callbackEntered.await(5, TimeUnit.SECONDS))
            when (change) {
                "retire" -> observer.stopObserving()
                "replace" -> currentEngine = FrameEngine()
                "generation" -> engine.sessionGeneration++
            }
            releaseCallback.countDown()
            assertTrue(publicationFinished.await(5, TimeUnit.SECONDS))
            assertTrue(host.container.stateFlow.value.display.displays.isEmpty())
            assertNull(host.container.stateFlow.value.display.selectedDisplayName)
        } finally {
            releaseCallback.countDown()
            observer.stopObserving()
            scope.cancel()
        }
    }

    @Test fun stoppedInFlightFrameCannotRepopulateClearedSink() = verifyRetirement(replace = false)

    @Test fun replacedInFlightFrameCannotOverwriteNewOwnerPicture() = verifyRetirement(replace = true)

    @Test fun clearingForReconnectRejectsFrameBeforeCollectorStops() = verifyRetirement(replace = false, stopBeforeClear = false)

    private fun verifyRetirement(replace: Boolean, stopBeforeClear: Boolean = true) = runBlocking {
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val oldEngine = FrameEngine()
        val newEngine = FrameEngine()
        val sink = MutableStateFlow<VideoFrame?>(null)
        val framePublication = SessionFramePublication()
        val lastFrameAt = AtomicLong(0)
        val oldEntered = CountDownLatch(1)
        val releaseOld = CountDownLatch(1)
        val oldFinished = CountDownLatch(1)
        val newPublished = CountDownLatch(1)
        val observer = SessionEngineObserver(
            scope = scope,
            framePublication = framePublication,
            onFrameCaptured = { _, _ -> }, onMetrics = {}, onHostIdle = {},
            onFrame = { frame, _, _, lease ->
                if (frame.timestampUs == 1L) {
                    oldEntered.countDown()
                    // Recording/file output is synchronous and cannot be recalled by
                    // coroutine cancellation once this callback has already begun.
                    check(releaseOld.await(5, TimeUnit.SECONDS))
                }
                lease.publish {
                    sink.value = frame
                    lastFrameAt.set(frame.timestampUs)
                }
                if (frame.timestampUs == 1L) oldFinished.countDown() else newPublished.countDown()
            },
            onDisplays = { _, _, _ -> }, onClipboardPreview = { _, _ -> }, onFileTransfer = { _, _ -> },
            onRemoteAudio = { _, _ -> }, onCollabCursor = {}, onClipboardSyncActive = {},
            onChat = {}, onConnectionEvent = { _, _ -> },
        )
        try {
            observer.observe(oldEngine) { ViewportPreset.Full }
            withTimeout(5_000) { oldEngine.frames.subscriptionCount.first { it > 0 } }
            oldEngine.frames.emit(frame(1))
            assertTrue(oldEntered.await(5, TimeUnit.SECONDS))
            if (stopBeforeClear) {
                val stopStarted = System.nanoTime()
                observer.stopObserving()
                assertTrue(System.nanoTime() - stopStarted < TimeUnit.MILLISECONDS.toNanos(500), "Stop must not wait for recording")
            }
            framePublication.retire {
                sink.value = null
                lastFrameAt.set(0)
            }
            if (replace) {
                observer.observe(newEngine) { ViewportPreset.Full }
                withTimeout(5_000) { newEngine.frames.subscriptionCount.first { it > 0 } }
                newEngine.frames.emit(frame(2))
                assertTrue(newPublished.await(5, TimeUnit.SECONDS))
            }
            releaseOld.countDown()
            assertTrue(oldFinished.await(5, TimeUnit.SECONDS))
            if (replace) {
                assertEquals(2L, sink.value?.timestampUs, "An old callback must not replace the new owner’s first picture")
                assertEquals(2L, lastFrameAt.get())
            } else {
                assertNull(sink.value, "An old callback must not repopulate a cleared session")
                assertEquals(0L, lastFrameAt.get(), "A retired callback must not refresh video liveness")
            }
        } finally {
            releaseOld.countDown()
            observer.stopObserving()
            scope.cancel()
        }
    }

    private fun frame(timestampUs: Long) = VideoFrame(2, 2, timestampUs, ByteArray(16), 8)

    private class FrameEngine : ProtocolEngine {
        override var sessionGeneration = 1L
        override val transport = TransportType.QUIC
        override val isConnected = true
        val frames = MutableSharedFlow<VideoFrame>()
        val displays = MutableSharedFlow<List<RemoteDisplay>>()
        override fun observeVideoFrames() = frames
        override fun observeDisplays() = displays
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
