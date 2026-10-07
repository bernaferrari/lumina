package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportType
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.protocol.VideoFrame
import com.lumina.eventlog.InteractionLogger
import com.lumina.eventlog.JsonlEventLogWriter
import com.lumina.plugins.DefaultPluginEventBus
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.orbitmvi.orbit.ContainerHost
import org.orbitmvi.orbit.container
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SessionFinderControllerTest {
    private class Host(scope: CoroutineScope) : ContainerHost<SessionUiState, SessionSideEffect> {
        override val container = scope.container<SessionUiState, SessionSideEffect>(SessionUiState(hostId = "box", finderVisible = true))
    }
    private class Engine : ProtocolEngine {
        val reads = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Result<RemoteDirectoryListing>>>()
        private val started = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        fun entered(path: String) = started.computeIfAbsent(path) { CompletableDeferred() }
        val uploads = mutableListOf<String>()
        override val transport = TransportType.QUIC
        override val isConnected = true
        override suspend fun connect(session: NegotiatedSession) = Result.success(Unit)
        override suspend fun disconnect() = Result.success(Unit)
        override fun observeVideoFrames() = emptyFlow<VideoFrame>()
        override fun observeMetrics() = emptyFlow<StreamMetrics>()
        override suspend fun sendInputEvent(event: InputEvent) = Result.success(Unit)
        override suspend fun sendClipboard(data: ClipboardPayload) = Result.success(Unit)
        override suspend fun requestFileTransfer(request: FileTransferRequest) = Result.success(FileTransferHandle("test", 0))
        override suspend fun startAudio() = Result.success(Unit)
        override suspend fun stopAudio() = Result.success(Unit)
        override suspend fun sendAudioFrame(frame: AudioFrame) = Result.success(Unit)
        override suspend fun listRemoteDirectory(path: String): Result<RemoteDirectoryListing> {
            entered(path).complete(Unit)
            return reads.getValue(path).await()
        }
        override suspend fun uploadFileToRemote(localPath: String, remoteDirectory: String): Result<FileTransferHandle> {
            uploads += remoteDirectory
            return Result.success(FileTransferHandle("upload", 0))
        }
    }

    @Test fun retiredDirectoryOwnerSettlesLoadingWithoutPublishingItsReply() = runTest {
        val host = Host(backgroundScope)
        val original = Engine()
        var current: ProtocolEngine = original
        val config = FakeConfigRepository(LuminaConfig())
        val logger = InteractionLogger(JsonlEventLogWriter("unused-test-events.jsonl"), config, DefaultPluginEventBus(), backgroundScope)
        val controller = SessionFinderController(host, backgroundScope, SessionRemoteIo(), logger) { current }
        val reply = CompletableDeferred<Result<RemoteDirectoryListing>>()
        original.reads["/held"] = reply
        val pending = controller.openRemoteFinderPath("/held")
        original.entered("/held").await()
        current = Engine()
        reply.complete(Result.success(RemoteDirectoryListing(currentPath = "/retired")))
        pending.join()
        assertFalse(host.container.stateFlow.value.finderLoading, "An obsolete request cannot strand the current finder in loading")
        assertEquals("/held", host.container.stateFlow.value.finderListing?.currentPath)
        kotlin.test.assertTrue(host.container.stateFlow.value.finderListing?.error?.contains("Connection interrupted") == true)
    }

    @Test fun lateDirectoryCannotReplaceNewNavigationOrAuthorizeUploadToOldFolder() = runTest {
        val host = Host(backgroundScope)
        val engine = Engine()
        val config = FakeConfigRepository(LuminaConfig())
        val logger = InteractionLogger(JsonlEventLogWriter("unused-test-events.jsonl"), config, DefaultPluginEventBus(), backgroundScope)
        val controller = SessionFinderController(host, backgroundScope, SessionRemoteIo(), logger) { engine }
        val old = CompletableDeferred<Result<RemoteDirectoryListing>>()
        val next = CompletableDeferred<Result<RemoteDirectoryListing>>()
        engine.reads["/old"] = old
        engine.reads["/next"] = next
        val oldRequest = controller.openRemoteFinderPath("/old")
        engine.entered("/old").await()
        val nextRequest = controller.openRemoteFinderPath("/next")
        engine.entered("/next").await()
        controller.uploadToRemoteFinderDirectory("/tmp/photo.png").join()
        assertEquals(emptyList(), engine.uploads)
        next.complete(Result.success(RemoteDirectoryListing(currentPath = "/next")))
        nextRequest.join()
        old.complete(Result.success(RemoteDirectoryListing(currentPath = "/old")))
        oldRequest.join()
        assertEquals("/next", host.container.stateFlow.value.finderListing?.currentPath)
        controller.uploadToRemoteFinderDirectory("/tmp/photo.png").join()
        assertEquals(listOf("/next"), engine.uploads)
        val late = CompletableDeferred<Result<RemoteDirectoryListing>>()
        engine.reads["/closed"] = late
        val lateRequest = controller.openRemoteFinderPath("/closed")
        engine.entered("/closed").await()
        controller.closeRemoteFinder().join()
        late.complete(Result.success(RemoteDirectoryListing(currentPath = "/closed")))
        lateRequest.join()
        assertFalse(host.container.stateFlow.value.finderVisible)
        assertFalse(host.container.stateFlow.value.finderLoading)
        assertEquals("/next", host.container.stateFlow.value.finderListing?.currentPath)
    }
}
