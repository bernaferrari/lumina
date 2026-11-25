package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportType
import com.lumina.engine.protocol.AudioFrame
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.InputEvent
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.RemoteDirShortcut
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.protocol.RemoteFileEntry
import com.lumina.engine.protocol.VideoFrame
import com.lumina.eventlog.InteractionLogger
import com.lumina.eventlog.JsonlEventLogWriter
import com.lumina.plugins.DefaultPluginEventBus
import com.lumina.ui.platform.stageTransfer
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_couldn_t_download_this_file_try
import com.lumina.ui.res.msg_couldn_t_download_this_folder_try
import com.lumina.ui.res.msg_couldn_t_upload_this_file_select
import com.lumina.ui.res.msg_couldn_t_upload_this_folder_select
import com.lumina.ui.text.uiText
import com.lumina.ui.viewmodel.SessionConnectionState
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionTransferState
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toPath
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.orbitContainer
import org.orbitmvi.orbit.syntax.Syntax
import uniffi.lumina_ffi.LuminaFfiException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SessionFinderControllerTest {
    private class Host(scope: CoroutineScope) : OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect> {
        override val container = scope.orbitContainer<SessionUiState, SessionSideEffect>(
            SessionUiState(
                connection = SessionConnectionState(
                    hostId = "box",
                ),
                transfers = SessionTransferState(
                    finderVisible = true,
                ),
            ),
        )
        val executions = mutableListOf<IntentExecution>()

        // Observe Orbit's execution job: its public tracking job completes even
        // when the underlying request is cancelled.
        override fun intent(registerIdling: Boolean, transformer: suspend Syntax<SessionUiState, SessionSideEffect>.() -> Unit): Job =
            super.intent(registerIdling) {
                val execution = IntentExecution(requireNotNull(currentCoroutineContext()[Job]))
                executions += execution
                execution.job.invokeOnCompletion { execution.completionCause = it }
                transformer()
            }
    }
    private data class IntentExecution(val job: Job, var completionCause: Throwable? = null)
    private class Engine : ProtocolEngine {
        val reads = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Result<RemoteDirectoryListing>>>()
        private val started = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        fun entered(path: String) = started.computeIfAbsent(path) { CompletableDeferred() }
        val uploads = mutableListOf<String>()
        val folderUploads = mutableListOf<Pair<String, String>>()
        val folderDownloads = mutableListOf<String>()
        val folderDownloadEntered = CompletableDeferred<Unit>()
        val folderUploadEntered = CompletableDeferred<Unit>()
        var folderDownloadReply: CompletableDeferred<Result<FileTransferHandle>>? = null
        var folderUploadReply: CompletableDeferred<Result<FileTransferHandle>>? = null
        var generation = 1L
        override val sessionGeneration get() = generation
        override suspend fun downloadRemoteFolder(remotePath: String): Result<FileTransferHandle> {
            folderDownloads += remotePath
            folderDownloadEntered.complete(Unit)
            return folderDownloadReply?.await() ?: Result.success(FileTransferHandle("folder-download", 0))
        }
        override suspend fun uploadFolderToRemote(localPath: String, remoteDirectory: String): Result<FileTransferHandle> {
            folderUploads += localPath to remoteDirectory
            folderUploadEntered.complete(Unit)
            return folderUploadReply?.await() ?: Result.success(FileTransferHandle("folder-upload", 0))
        }
        val downloads = mutableListOf<String>()
        val directoryCalls = mutableListOf<String>()
        val downloadEntered = CompletableDeferred<Unit>()
        val uploadEntered = CompletableDeferred<Unit>()
        var downloadReply: CompletableDeferred<Result<FileTransferHandle>>? = null
        var uploadReply: CompletableDeferred<Result<FileTransferHandle>>? = null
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
            directoryCalls += path
            entered(path).complete(Unit)
            return reads.getValue(path).await()
        }
        override suspend fun uploadFileToRemote(localPath: String, remoteDirectory: String): Result<FileTransferHandle> {
            uploads += remoteDirectory
            uploadEntered.complete(Unit)
            return uploadReply?.await() ?: Result.success(FileTransferHandle("upload", 0))
        }
        override suspend fun downloadRemoteFile(remotePath: String): Result<FileTransferHandle> {
            downloads += remotePath
            downloadEntered.complete(Unit)
            return downloadReply?.await() ?: Result.success(FileTransferHandle("download", 0))
        }
    }

    @Test fun retiredDirectoryOwnerSettlesLoadingWithoutPublishingItsReply() = runTest {
        val host = Host(backgroundScope)
        val original = Engine()
        var current: ProtocolEngine = original
        val config = FakeConfigRepository(LuminaConfig())
        val logger = InteractionLogger(JsonlEventLogWriter("unused-test-events.jsonl"), config, DefaultPluginEventBus(), backgroundScope)
        val controller = SessionFinderController(host, SessionRemoteIo(), logger) { current }
        val reply = CompletableDeferred<Result<RemoteDirectoryListing>>()
        original.reads["/held"] = reply
        val pending = controller.openRemoteFinderPath("/held")
        original.entered("/held").await()
        current = Engine()
        reply.complete(Result.success(RemoteDirectoryListing(currentPath = "/retired")))
        pending.join()
        assertFalse(
            host.container.stateFlow.value.transfers.finderLoading,
            "An obsolete request cannot strand the current finder in loading",
        )
        assertEquals("/held", host.container.stateFlow.value.transfers.finderListing?.currentPath)
        kotlin.test.assertTrue(host.container.stateFlow.value.transfers.finderListing?.error == FinderError.CONNECTION_INTERRUPTED.code)
    }

    @Test fun lateDirectoryCannotReplaceNewNavigationOrAuthorizeUploadToOldFolder() = runTest {
        val host = Host(backgroundScope)
        val engine = Engine()
        val config = FakeConfigRepository(LuminaConfig())
        val logger = InteractionLogger(JsonlEventLogWriter("unused-test-events.jsonl"), config, DefaultPluginEventBus(), backgroundScope)
        val controller = SessionFinderController(host, SessionRemoteIo(), logger) { engine }
        val old = CompletableDeferred<Result<RemoteDirectoryListing>>()
        val next = CompletableDeferred<Result<RemoteDirectoryListing>>()
        engine.reads["/old"] = old
        engine.reads["/next"] = next
        val oldRequest = controller.openRemoteFinderPath("/old")
        engine.entered("/old").await()
        val nextRequest = controller.openRemoteFinderPath("/next")
        engine.entered("/next").await()
        controller.uploadSelectedFile(controller.beginFileUploadSelection(), "/tmp/photo.png").join()
        assertEquals(emptyList(), engine.uploads)
        next.complete(Result.success(RemoteDirectoryListing(currentPath = "/next")))
        nextRequest.join()
        old.complete(Result.success(RemoteDirectoryListing(currentPath = "/old")))
        oldRequest.join()
        assertEquals("/next", host.container.stateFlow.value.transfers.finderListing?.currentPath)
        controller.uploadSelectedFile(controller.beginFileUploadSelection(), "/tmp/photo.png").join()
        assertEquals(listOf("/next"), engine.uploads)
        val late = CompletableDeferred<Result<RemoteDirectoryListing>>()
        engine.reads["/closed"] = late
        val lateRequest = controller.openRemoteFinderPath("/closed")
        engine.entered("/closed").await()
        controller.closeRemoteFinder().join()
        late.complete(Result.success(RemoteDirectoryListing(currentPath = "/closed")))
        lateRequest.join()
        assertFalse(host.container.stateFlow.value.transfers.finderVisible)
        assertFalse(host.container.stateFlow.value.transfers.finderLoading)
        assertEquals("/next", host.container.stateFlow.value.transfers.finderListing?.currentPath)
    }

    @Test fun emptyAndNativeDirectoryFailuresShowRecoveryAndRefreshThroughTheSameOwner() = runTest {
        for (error in listOf(IllegalStateException(""), LuminaFfiException.Transport())) {
            val host = Host(backgroundScope)
            val engine = Engine()
            val controller = controller(host, engine, backgroundScope)
            val reply = CompletableDeferred<Result<RemoteDirectoryListing>>()
            engine.reads["/current"] = reply
            val pending = controller.openRemoteFinderPath("/current")
            engine.entered("/current").await()
            reply.complete(Result.failure(error))
            pending.join()
            val failed = host.container.stateFlow.value
            assertFalse(failed.transfers.finderLoading)
            assertEquals("/current", failed.transfers.finderListing?.currentPath)
            assertEquals(FinderError.COULD_NOT_OPEN.code, failed.transfers.finderListing?.error)
            assertEquals(
                ConnectionStatus.DISCONNECTED,
                failed.connection.connectionStatus,
                "A file failure cannot relabel the session’s connection",
            )
            val recovered = RemoteDirectoryListing(currentPath = "/current")
            engine.reads["/current"] = CompletableDeferred(Result.success(recovered))
            controller.refreshRemoteFinder().join()
            assertEquals(recovered, host.container.stateFlow.value.transfers.finderListing)
            assertEquals(listOf("/current", "/current"), engine.directoryCalls)
            assertTrue(engine.uploads.isEmpty())
            assertTrue(engine.downloads.isEmpty())
        }
    }

    @Test fun emptyAndNativeFileAdmissionFailuresHaveOperationSpecificRecoveryWithoutRetrying() = runTest {
        for (error in listOf(IllegalStateException(""), LuminaFfiException.FileTransfer())) {
            val host = Host(backgroundScope)
            val engine = Engine()
            val controller = controller(host, engine, backgroundScope)
            val listing = RemoteDirectoryListing(currentPath = "/current")
            engine.reads["/current"] = CompletableDeferred(Result.success(listing))
            controller.openRemoteFinderPath("/current").join()
            val before = host.container.stateFlow.value
            val entry = RemoteFileEntry("notes.txt", "/current/notes.txt", false, 4096)
            val download = CompletableDeferred<Result<FileTransferHandle>>()
            engine.downloadReply = download
            val downloading = controller.downloadRemoteFinderFile(entry)
            engine.downloadEntered.await()
            download.complete(Result.failure(error))
            downloading.join()
            assertEquals(
                SessionSideEffect.ShowToast(uiText(Res.string.msg_couldn_t_download_this_file_try)),
                host.container.sideEffectFlow.first(),
            )
            val upload = CompletableDeferred<Result<FileTransferHandle>>()
            engine.uploadReply = upload
            val uploading = controller.uploadSelectedFile(controller.beginFileUploadSelection(), "/tmp/photo.png")
            engine.uploadEntered.await()
            upload.complete(Result.failure(error))
            uploading.join()
            assertEquals(
                SessionSideEffect.ShowToast(uiText(Res.string.msg_couldn_t_upload_this_file_select)),
                host.container.sideEffectFlow.first(),
            )
            assertEquals(before, host.container.stateFlow.value)
            assertEquals(listOf("/current/notes.txt"), engine.downloads)
            assertEquals(listOf("/current"), engine.uploads)
            assertEquals(listOf("/current"), engine.directoryCalls, "Admission failures cannot borrow a new folder or connection")
        }
    }

    @Test fun hostFolderErrorHasSafeCopyWithoutChangingItsPathOrShortcuts() = runTest {
        val host = Host(backgroundScope)
        val engine = Engine()
        val controller = controller(host, engine, backgroundScope)
        val raw = RemoteDirectoryListing(
            currentPath = "/current/private",
            parentPath = "/current",
            shortcuts = listOf(RemoteDirShortcut("home", "Home", "/current")),
            error = "Permission denied (os error 13): /private/path/not-for-ui",
        )
        val reply = CompletableDeferred<Result<RemoteDirectoryListing>>()
        engine.reads[raw.currentPath] = reply
        val pending = controller.openRemoteFinderPath(raw.currentPath)
        engine.entered(raw.currentPath).await()
        reply.complete(Result.success(raw))
        pending.join()
        assertEquals(
            raw.copy(error = FinderError.COULD_NOT_OPEN.code),
            host.container.stateFlow.value.transfers.finderListing,
        )
        assertFalse(host.container.stateFlow.value.transfers.finderLoading)
        assertEquals(listOf(raw.currentPath), engine.directoryCalls)
        assertTrue(engine.uploads.isEmpty())
        assertTrue(engine.downloads.isEmpty())
    }

    @Test fun resultCancellationEscapesFolderAndDownloadRequestsWithoutAFailureToast() = runTest {
        for (folder in listOf(true, false)) {
            val host = Host(backgroundScope)
            val engine = Engine()
            val controller = controller(host, engine, backgroundScope)
            val effects = mutableListOf<SessionSideEffect>()
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { host.container.sideEffectFlow.collect { effects += it } }
            val cancellation = CancellationException("request owner retired")
            val pending = if (folder) {
                engine.reads["/cancelled"] = CompletableDeferred(Result.failure(cancellation))
                controller.openRemoteFinderPath("/cancelled")
            } else {
                engine.downloadReply = CompletableDeferred(Result.failure(cancellation))
                controller.downloadRemoteFinderFile(RemoteFileEntry("notes.txt", "/current/notes.txt", false, 4096))
            }
            pending.join()
            runCurrent()
            val execution = host.executions.single()
            assertTrue(execution.job.isCancelled)
            assertSame(cancellation, execution.completionCause)
            assertTrue(effects.isEmpty(), "Cancellation must not become a recoverable file error")
        }
    }

    @Test fun successfulDownloadCannotPostFeedbackAfterEngineReplacement() = runTest {
        assertStaleAdmissionDoesNotPublishFeedback(upload = false, succeeds = true, replaceEngine = true)
    }

    @Test fun failedDownloadCannotPostFeedbackAfterEngineReplacement() = runTest {
        assertStaleAdmissionDoesNotPublishFeedback(upload = false, succeeds = false, replaceEngine = true)
    }

    @Test fun successfulDownloadCannotPostFeedbackAfterHostIdentityChanges() = runTest {
        assertStaleAdmissionDoesNotPublishFeedback(upload = false, succeeds = true, replaceEngine = false)
    }

    @Test fun failedDownloadCannotPostFeedbackAfterHostIdentityChanges() = runTest {
        assertStaleAdmissionDoesNotPublishFeedback(upload = false, succeeds = false, replaceEngine = false)
    }

    @Test fun successfulUploadCannotPostFeedbackAfterEngineReplacement() = runTest {
        assertStaleAdmissionDoesNotPublishFeedback(upload = true, succeeds = true, replaceEngine = true)
    }

    @Test fun failedUploadCannotPostFeedbackAfterEngineReplacement() = runTest {
        assertStaleAdmissionDoesNotPublishFeedback(upload = true, succeeds = false, replaceEngine = true)
    }

    @Test fun successfulUploadCannotPostFeedbackAfterHostIdentityChanges() = runTest {
        assertStaleAdmissionDoesNotPublishFeedback(upload = true, succeeds = true, replaceEngine = false)
    }

    @Test fun failedUploadCannotPostFeedbackAfterHostIdentityChanges() = runTest {
        assertStaleAdmissionDoesNotPublishFeedback(upload = true, succeeds = false, replaceEngine = false)
    }

    private suspend fun TestScope.assertStaleAdmissionDoesNotPublishFeedback(upload: Boolean, succeeds: Boolean, replaceEngine: Boolean) {
        val host = Host(backgroundScope)
        val original = Engine()
        val replacement = Engine()
        var current: ProtocolEngine = original
        val io = SessionRemoteIo()
        val config = FakeConfigRepository(LuminaConfig())
        val logger = InteractionLogger(JsonlEventLogWriter("unused-test-events.jsonl"), config, DefaultPluginEventBus(), backgroundScope)
        val controller = SessionFinderController(host, io, logger) { current }
        host.intent {
            reduce {
                state.copy(
                    connection = state.connection.copy(
                        connectionStatus = ConnectionStatus.CONNECTED,
                    ),
                )
            }
        }.join()
        original.reads["/current"] = CompletableDeferred(Result.success(RemoteDirectoryListing(currentPath = "/current")))
        controller.openRemoteFinderPath("/current").join()
        val effects = mutableListOf<SessionSideEffect>()
        backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { host.container.sideEffectFlow.collect { effects += it } }
        val fs = FileSystem.SYSTEM
        val scratch = Files.createTempDirectory("lumina-finder-retired-admission-").toString().toPath()
        try {
            val localPath = if (upload) {
                stageTransfer("upload", "photo.png", scratch) { fs.write(it) { writeUtf8("owned stage") } }.getOrThrow()
            } else {
                (scratch / "unused-source").toString()
            }
            val reply = CompletableDeferred<Result<FileTransferHandle>>()
            val pending = if (upload) {
                original.uploadReply = reply
                controller.uploadSelectedFile(controller.beginFileUploadSelection(), localPath)
            } else {
                original.downloadReply = reply
                controller.downloadRemoteFinderFile(RemoteFileEntry("notes.txt", "/current/notes.txt", false, 4096))
            }
            (if (upload) original.uploadEntered else original.downloadEntered).await()
            if (replaceEngine) {
                current = replacement
            } else {
                // Exercise the real Orbit reducer while the captured owner's admission waits.
                host.intent {
                    reduce {
                        state.copy(
                            connection = state.connection.copy(
                                hostId = "replacement-computer",
                            ),
                        )
                    }
                }.join()
            }
            val replacementState = host.container.stateFlow.value
            reply.complete(
                if (succeeds) {
                    Result.success(
                        FileTransferHandle("old-admission", 0),
                    )
                } else {
                    Result.failure(IllegalStateException("old admission failed"))
                },
            )
            pending.join()
            runCurrent()
            if (upload) {
                if (succeeds) {
                    assertTrue(fs.exists(localPath.toPath()), "An accepted owned stage stays alive until its original receiver finishes")
                    io.onFileTransfers(original, listOf(FileTransferProgress("old-admission", 0, 0, state = FileTransferState.Completed)))
                }
                assertFalse(fs.exists(localPath.toPath()), "Stale feedback suppression cannot bypass actual owned staging cleanup")
            }
            assertTrue(effects.isEmpty(), "An old admission cannot announce progress or failure in the replacement session: $effects")
            assertEquals(replacementState, host.container.stateFlow.value)
            assertEquals(if (upload) listOf("/current") else emptyList(), original.uploads)
            assertEquals(if (upload) emptyList() else listOf("/current/notes.txt"), original.downloads)
            assertTrue(replacement.uploads.isEmpty())
            assertTrue(replacement.downloads.isEmpty(), "A late reply cannot start a replacement-owner transfer")
            assertTrue(replacement.directoryCalls.isEmpty(), "A late reply cannot navigate the replacement owner’s files")
        } finally {
            io.retireEngine(original)
            io.retireEngine(replacement)
            fs.deleteRecursively(scratch)
        }
    }

    @Test fun downloadingFolderDoesNotNavigateAndNeedsActualOptionalCapability() = runTest {
        val host = Host(backgroundScope)
        val engine = Engine()
        val config = FakeConfigRepository(LuminaConfig())
        val logger = InteractionLogger(JsonlEventLogWriter("unused-test-events.jsonl"), config, DefaultPluginEventBus(), backgroundScope)
        val controller = SessionFinderController(host, SessionRemoteIo(), logger) { engine }
        val entry = com.lumina.engine.protocol.RemoteFileEntry("目录", "/dest/目录", true, 0)
        engine.reads["/dest"] = CompletableDeferred(Result.success(RemoteDirectoryListing(currentPath = "/dest", entries = listOf(entry))))
        controller.openRemoteFinderPath("/dest").join()
        controller.downloadRemoteFinderFolder(entry).join()
        assertEquals(emptyList(), engine.folderDownloads)
        assertEquals(null, controller.beginFolderUploadSelection())
        engine.reads["/dest"] = CompletableDeferred(
            Result.success(
                RemoteDirectoryListing(
                    currentPath = "/dest",
                    entries = listOf(entry),
                    folderTransfer = com.lumina.engine.protocol.FolderTransferCapability(1, true, true),
                ),
            ),
        )
        controller.openRemoteFinderPath("/dest").join()
        controller.downloadRemoteFinderFolder(entry).join()
        assertEquals(listOf(entry.path), engine.folderDownloads)
        assertEquals("/dest", host.container.stateFlow.value.transfers.finderListing?.currentPath)
        assertEquals(listOf("/dest"), engine.reads.keys.toList(), "Folder download cannot navigate into its source")
    }

    @Test fun filePickerCannotRedirectStagedSourceAcrossNavigationConnectionOrComputer() = runTest {
        val scratch = Files.createTempDirectory("finder-picker-owner").toString().toPath()
        val fs = FileSystem.SYSTEM
        try {
            for (replacement in listOf("directory", "generation", "computer", "foreground")) {
                val host = Host(backgroundScope)
                val original = Engine()
                var current: ProtocolEngine = original
                var foreground = Any()
                val logger = InteractionLogger(
                    JsonlEventLogWriter("unused-test-events.jsonl"),
                    FakeConfigRepository(LuminaConfig()),
                    DefaultPluginEventBus(),
                    backgroundScope,
                )
                val io = SessionRemoteIo()
                val controller = SessionFinderController(host, io, logger, foregroundLease = { foreground }) { current }
                original.reads["/dest"] = CompletableDeferred(Result.success(RemoteDirectoryListing(currentPath = "/dest")))
                original.reads["/elsewhere"] = CompletableDeferred(Result.success(RemoteDirectoryListing(currentPath = "/elsewhere")))
                controller.openRemoteFinderPath("/dest").join()
                val selected = kotlin.test.assertNotNull(controller.beginFileUploadSelection())
                val path = stageTransfer("upload", "selected.txt", scratch) { fs.write(it) { writeUtf8("private source") } }.getOrThrow()
                when (replacement) {
                    "directory" -> controller.openRemoteFinderPath("/elsewhere").join()
                    "generation" -> original.generation++
                    "computer" -> current = Engine()
                    "foreground" -> foreground = Any()
                }
                controller.uploadSelectedFile(selected, path).join()
                assertTrue(original.uploads.isEmpty())
                assertTrue((current as Engine).uploads.isEmpty())
                assertFalse(fs.exists(path.toPath()), "A rejected picker source must be released")
                io.retireEngine(original)
                io.retireEngine(current)
            }
        } finally {
            fs.deleteRecursively(scratch)
        }
    }

    @Test fun selectedFileUsesOnlyTheCapturedDirectoryAndOwner() = runTest {
        val host = Host(backgroundScope)
        val engine = Engine()
        val controller = controller(host, engine, backgroundScope)
        engine.reads["/dest"] = CompletableDeferred(Result.success(RemoteDirectoryListing(currentPath = "/dest")))
        controller.openRemoteFinderPath("/dest").join()
        val selected = kotlin.test.assertNotNull(controller.beginFileUploadSelection())
        controller.uploadSelectedFile(selected, "/chosen/notes.txt").join()
        assertEquals(listOf("/dest"), engine.uploads)
    }

    @Test fun folderPickerCannotRedirectSelectionAcrossConnectionGenerationOrComputer() = runTest {
        val host = Host(backgroundScope)
        val original = Engine()
        var current: ProtocolEngine = original
        val config = FakeConfigRepository(LuminaConfig())
        val logger = InteractionLogger(JsonlEventLogWriter("unused-test-events.jsonl"), config, DefaultPluginEventBus(), backgroundScope)
        val controller = SessionFinderController(host, SessionRemoteIo(), logger) { current }
        original.reads["/dest"] = CompletableDeferred(
            Result.success(
                RemoteDirectoryListing(
                    currentPath = "/dest",
                    folderTransfer = com.lumina.engine.protocol.FolderTransferCapability(1, true, true),
                ),
            ),
        )
        controller.openRemoteFinderPath("/dest").join()
        val retiredGeneration = kotlin.test.assertNotNull(controller.beginFolderUploadSelection())
        original.generation++
        controller.uploadSelectedFolder(retiredGeneration, "/chosen/never-delete").join()
        assertTrue(original.folderUploads.isEmpty())
        val retiredComputer = kotlin.test.assertNotNull(controller.beginFolderUploadSelection())
        val replacement = Engine()
        current = replacement
        controller.uploadSelectedFolder(retiredComputer, "/chosen/never-delete").join()
        assertTrue(original.folderUploads.isEmpty())
        assertTrue(replacement.folderUploads.isEmpty())
    }

    @Test fun acceptedFolderSelectionUsesCapturedDestinationAndOnlyFolderOwnedEngineCall() = runTest {
        val host = Host(backgroundScope)
        val engine = Engine()
        val config = FakeConfigRepository(LuminaConfig())
        val logger = InteractionLogger(JsonlEventLogWriter("unused-test-events.jsonl"), config, DefaultPluginEventBus(), backgroundScope)
        val controller = SessionFinderController(host, SessionRemoteIo(), logger) { engine }
        engine.reads["/dest"] = CompletableDeferred(
            Result.success(
                RemoteDirectoryListing(
                    currentPath = "/dest",
                    folderTransfer = com.lumina.engine.protocol.FolderTransferCapability(1, true, true),
                ),
            ),
        )
        controller.openRemoteFinderPath("/dest").join()
        val selected = kotlin.test.assertNotNull(controller.beginFolderUploadSelection())
        controller.uploadSelectedFolder(selected, "/chosen/旅行 📁").join()
        assertEquals(listOf("/chosen/旅行 📁" to "/dest"), engine.folderUploads)
        assertTrue(engine.uploads.isEmpty())
        val prior = kotlin.test.assertNotNull(controller.beginFolderUploadSelection())
        controller.closeRemoteFinder().join()
        controller.uploadSelectedFolder(prior, "/chosen/second").join()
        assertEquals(1, engine.folderUploads.size)
    }

    @Test fun folderResultCancellationEscapesUploadAndDownloadWithoutAFailureToast() = runTest {
        for (upload in listOf(true, false)) {
            val host = Host(backgroundScope)
            val engine = Engine()
            val controller = controller(host, engine, backgroundScope)
            val entry = RemoteFileEntry("docs", "/dest/docs", true, 0)
            engine.reads["/dest"] = CompletableDeferred(
                Result.success(
                    RemoteDirectoryListing(
                        currentPath = "/dest",
                        entries = listOf(entry),
                        folderTransfer = com.lumina.engine.protocol.FolderTransferCapability(1, true, true),
                    ),
                ),
            )
            controller.openRemoteFinderPath("/dest").join()
            val effects = mutableListOf<SessionSideEffect>()
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { host.container.sideEffectFlow.collect { effects += it } }
            val cancellation = CancellationException("folder owner retired")
            val pending = if (upload) {
                engine.folderUploadReply = CompletableDeferred(Result.failure(cancellation))
                controller.uploadSelectedFolder(kotlin.test.assertNotNull(controller.beginFolderUploadSelection()), "/chosen/source")
            } else {
                engine.folderDownloadReply = CompletableDeferred(Result.failure(cancellation))
                controller.downloadRemoteFinderFolder(entry)
            }
            pending.join()
            runCurrent()
            val execution = host.executions.last()
            assertTrue(execution.job.isCancelled)
            assertSame(cancellation, execution.completionCause)
            assertTrue(effects.isEmpty(), "Cancellation must not become a recoverable folder error")
        }
    }

    @Test fun folderAdmissionFailuresHaveNonblankSafeRecoveryCopy() = runTest {
        for (upload in listOf(true, false)) {
            for (failure in listOf(
                IllegalStateException(""),
                LuminaFfiException.Transport(),
                IllegalStateException("private remote path"),
            )) {
                val host = Host(backgroundScope)
                val engine = Engine()
                val controller = controller(host, engine, backgroundScope)
                val entry = RemoteFileEntry("docs", "/dest/docs", true, 0)
                engine.reads["/dest"] = CompletableDeferred(
                    Result.success(
                        RemoteDirectoryListing(
                            currentPath = "/dest",
                            entries = listOf(entry),
                            folderTransfer = com.lumina.engine.protocol.FolderTransferCapability(1, true, true),
                        ),
                    ),
                )
                controller.openRemoteFinderPath("/dest").join()
                val effects = mutableListOf<SessionSideEffect>()
                backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { host.container.sideEffectFlow.collect { effects += it } }
                if (upload) {
                    engine.folderUploadReply = CompletableDeferred(Result.failure(failure))
                    controller.uploadSelectedFolder(
                        kotlin.test.assertNotNull(controller.beginFolderUploadSelection()),
                        "/chosen/source",
                    ).join()
                } else {
                    engine.folderDownloadReply = CompletableDeferred(Result.failure(failure))
                    controller.downloadRemoteFinderFolder(entry).join()
                }
                runCurrent()
                assertEquals(
                    listOf<SessionSideEffect>(
                        SessionSideEffect.ShowToast(
                            if (upload) {
                                uiText(Res.string.msg_couldn_t_upload_this_folder_select)
                            } else {
                                uiText(Res.string.msg_couldn_t_download_this_folder_try)
                            },
                        ),
                    ),
                    effects,
                )
                assertEquals("/dest", host.container.stateFlow.value.transfers.finderListing?.currentPath)
            }
        }
    }

    @Test fun folderAdmissionsCannotAnnounceFeedbackInAReplacementOwnerHostOrGeneration() = runTest {
        for (upload in listOf(true, false)) {
            for (succeeds in listOf(true, false)) {
                for (replacementKind in listOf("owner", "host", "generation")) {
                    val host = Host(backgroundScope)
                    val original = Engine()
                    val replacement = Engine()
                    var current: ProtocolEngine = original
                    val config = FakeConfigRepository(LuminaConfig())
                    val logger =
                        InteractionLogger(JsonlEventLogWriter("unused-test-events.jsonl"), config, DefaultPluginEventBus(), backgroundScope)
                    val controller = SessionFinderController(host, SessionRemoteIo(), logger) { current }
                    val entry = RemoteFileEntry("docs", "/dest/docs", true, 0)
                    original.reads["/dest"] = CompletableDeferred(
                        Result.success(
                            RemoteDirectoryListing(
                                currentPath = "/dest",
                                entries = listOf(entry),
                                folderTransfer = com.lumina.engine.protocol.FolderTransferCapability(1, true, true),
                            ),
                        ),
                    )
                    controller.openRemoteFinderPath("/dest").join()
                    val effects = mutableListOf<SessionSideEffect>()
                    backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { host.container.sideEffectFlow.collect { effects += it } }
                    val reply = CompletableDeferred<Result<FileTransferHandle>>()
                    val pending = if (upload) {
                        original.folderUploadReply = reply
                        controller.uploadSelectedFolder(
                            kotlin.test.assertNotNull(controller.beginFolderUploadSelection()),
                            "/chosen/source",
                        )
                    } else {
                        original.folderDownloadReply = reply
                        controller.downloadRemoteFinderFolder(entry)
                    }
                    (if (upload) original.folderUploadEntered else original.folderDownloadEntered).await()
                    when (replacementKind) {
                        "owner" -> current = replacement
                        "host" -> host.intent {
                            reduce {
                                state.copy(
                                    connection = state.connection.copy(
                                        hostId = "replacement-computer",
                                    ),
                                )
                            }
                        }.join()
                        "generation" -> original.generation++
                    }
                    val replacementState = host.container.stateFlow.value
                    reply.complete(
                        if (succeeds) {
                            Result.success(
                                FileTransferHandle("old-folder-admission", 0),
                            )
                        } else {
                            Result.failure(IllegalStateException("old private remote path"))
                        },
                    )
                    pending.join()
                    runCurrent()
                    assertTrue(effects.isEmpty(), "A retired folder admission cannot announce progress or failure")
                    assertEquals(replacementState, host.container.stateFlow.value)
                    assertEquals(if (upload) listOf("/chosen/source" to "/dest") else emptyList(), original.folderUploads)
                    assertEquals(if (upload) emptyList() else listOf(entry.path), original.folderDownloads)
                    assertTrue(replacement.folderUploads.isEmpty())
                    assertTrue(replacement.folderDownloads.isEmpty())
                    assertTrue(replacement.directoryCalls.isEmpty(), "A late reply cannot navigate the replacement owner")
                }
            }
        }
    }

    private fun controller(host: Host, engine: Engine, scope: CoroutineScope): SessionFinderController {
        val config = FakeConfigRepository(LuminaConfig())
        val logger = InteractionLogger(JsonlEventLogWriter("unused-test-events.jsonl"), config, DefaultPluginEventBus(), scope)
        return SessionFinderController(host, SessionRemoteIo(), logger) { engine }
    }
}
