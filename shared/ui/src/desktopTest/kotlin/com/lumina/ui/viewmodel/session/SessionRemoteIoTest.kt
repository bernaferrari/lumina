package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.TransportType
import com.lumina.domain.security.SessionPermissions
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.RemoteFileEntry
import com.lumina.ui.platform.ClipboardContent
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * GAP-09: file-transfer denial and missing-engine cases must surface as
 * non-null [Result] failures (which the finder toast path renders) instead of
 * the silent `null` skips they used to be, matching [SessionRemoteIo.uploadFile]'s
 * contract.
 */
class SessionRemoteIoTest {
    private val fileTransferDenied = SessionPermissions(canFileTransfer = false)
    private val fileEntry = RemoteFileEntry(
        name = "notes.txt",
        path = "/remote/notes.txt",
        isDirectory = false,
        sizeBytes = 12,
    )

    @Test
    fun downloadFileSurfacesDeniedPermissionsAsFailure() = runBlocking {
        val outcome = SessionRemoteIo().downloadFile(engine = null, entry = fileEntry, permissions = fileTransferDenied)

        val error = assertIs<TransferRefusedException>(assertNotNull(outcome).exceptionOrNull())
        assertEquals(TransferRefusal.FILE_TRANSFER_DISABLED, error.refusal)
    }

    @Test
    fun downloadFileSurfacesDirectoryEntriesAsFailure() = runBlocking {
        val directory = fileEntry.copy(name = "docs", path = "/remote/docs", isDirectory = true)

        val outcome = SessionRemoteIo().downloadFile(engine = null, entry = directory, permissions = SessionPermissions())

        val error = assertIs<TransferRefusedException>(assertNotNull(outcome).exceptionOrNull())
        assertEquals(TransferRefusal.ENTRY_IS_A_FOLDER, error.refusal)
    }

    @Test
    fun downloadFileSurfacesMissingEngineAsFailure() = runBlocking {
        val outcome = SessionRemoteIo().downloadFile(engine = null, entry = fileEntry, permissions = SessionPermissions())

        val error = assertIs<TransferRefusedException>(assertNotNull(outcome).exceptionOrNull())
        assertEquals(TransferRefusal.NOT_CONNECTED, error.refusal)
    }

    @Test
    fun uploadToFinderSurfacesDeniedPermissionsAsFailure() = runBlocking {
        val outcome =
            SessionRemoteIo()
                .uploadToFinder(engine = null, localPath = "/tmp/photo.png", remoteDir = null, permissions = fileTransferDenied)

        val error = assertIs<TransferRefusedException>(assertNotNull(outcome).exceptionOrNull())
        assertEquals(TransferRefusal.FILE_TRANSFER_DISABLED, error.refusal)
    }

    @Test
    fun uploadToFinderSurfacesBlankPathAsFailure() = runBlocking {
        val outcome = SessionRemoteIo().uploadToFinder(engine = null, localPath = "", remoteDir = null, permissions = SessionPermissions())

        val error = assertIs<TransferRefusedException>(assertNotNull(outcome).exceptionOrNull())
        assertEquals(TransferRefusal.NO_FILE_SELECTED, error.refusal)
    }

    @Test
    fun uploadToFinderSurfacesMissingEngineAsFailure() = runBlocking {
        val outcome =
            SessionRemoteIo()
                .uploadToFinder(engine = null, localPath = "/tmp/photo.png", remoteDir = "/remote", permissions = SessionPermissions())

        val error = assertIs<TransferRefusedException>(assertNotNull(outcome).exceptionOrNull())
        assertEquals(TransferRefusal.NOT_CONNECTED, error.refusal)
    }

    @Test fun deniedFolderUploadNeverRetiresChosenSourceAsDisposableStaging() = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("lumina-chosen-folder-")
        val original = root.resolve("keep ü 🦀.txt")
        java.nio.file.Files.writeString(original, "user original")
        try {
            val result = SessionRemoteIo().uploadFolder(null, root.toString(), "/remote", fileTransferDenied)
            assertEquals(TransferRefusal.FILE_TRANSFER_DISABLED, (result.exceptionOrNull() as? TransferRefusedException)?.refusal)
            assertEquals("user original", java.nio.file.Files.readString(original))
            kotlin.test.assertTrue(java.nio.file.Files.isDirectory(root))
        } finally {
            java.nio.file.Files.deleteIfExists(original)
            java.nio.file.Files.deleteIfExists(root)
        }
    }

    @Test fun deniedAndNonDirectoryDownloadsCannotStartFolderOperation() = runBlocking {
        val io = SessionRemoteIo()
        val folder = fileEntry.copy(isDirectory = true)
        assertEquals(
            TransferRefusal.FILE_TRANSFER_DISABLED,
            (io.downloadFolder(null, folder, fileTransferDenied).exceptionOrNull() as? TransferRefusedException)?.refusal,
        )
        assertEquals(
            TransferRefusal.SELECT_A_FOLDER,
            (io.downloadFolder(null, fileEntry, SessionPermissions()).exceptionOrNull() as? TransferRefusedException)?.refusal,
        )
        assertEquals(
            TransferRefusal.NOT_CONNECTED,
            (io.downloadFolder(null, folder, SessionPermissions()).exceptionOrNull() as? TransferRefusedException)?.refusal,
        )
    }

    @Test
    fun clipboardImageUsesRemoteClipboardWithoutFileTransferOnEveryTransport() = runBlocking {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val image = ClipboardContent.Image(bytes, "clipboard.png", "image/png")
        listOf(
            TransportType.GLIFF,
            TransportType.VNC,
            TransportType.RDP,
            TransportType.QUIC,
            TransportType.WEBRTC,
        ).forEach { transportType ->
            val sent = mutableListOf<ClipboardPayload>()
            val engine = object : SessionFeatureTestEngine() {
                override val transport = transportType
                override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> {
                    sent.add(data)
                    return Result.success(Unit)
                }
                override suspend fun requestFileTransfer(request: FileTransferRequest): Result<FileTransferHandle> =
                    error("clipboard image must not stage a file")
            }

            val outcome = SessionRemoteIo().sendClipboardToHost(engine, SessionPermissions(canFileTransfer = false), { true }) { image }

            val clipboard = assertIs<SessionRemoteIo.ClipboardSendOutcome.ClipboardUpdated>(outcome)
            assertTrue(clipboard.result.isSuccess)
            assertEquals("image/png", sent.single().imageMimeType)
            assertEquals(bytes.toList(), sent.single().imageBytes?.toList())

            val interrupted = SessionRemoteIo().sendClipboardToHost(engine, SessionPermissions(canFileTransfer = false), {
                false
            }) { image }
            assertIs<SessionRemoteIo.ClipboardSendOutcome.Interrupted>(interrupted)

            val denied = SessionRemoteIo().sendClipboardToHost(
                engine,
                SessionPermissions(canFileTransfer = false, canClipboard = false),
                { true },
            ) { error("unauthorized clipboard read") }
            assertIs<SessionRemoteIo.ClipboardSendOutcome.Empty>(denied)
            assertEquals(1, sent.size)
        }
    }

    @Test
    fun clipboardOnlyTextUsesRemoteClipboardWithoutPasteInput() = runBlocking {
        val sent = mutableListOf<ClipboardPayload>()
        var pasteCalls = 0
        val engine = object : SessionFeatureTestEngine() {
            override suspend fun sendClipboard(data: ClipboardPayload): Result<Unit> {
                sent.add(data)
                return Result.success(Unit)
            }
            override suspend fun sendPasteText(text: String): Result<Unit> {
                pasteCalls++
                return Result.success(Unit)
            }
        }

        val outcome = SessionRemoteIo().sendClipboardToHost(
            engine,
            SessionPermissions(canInput = false),
            { true },
            canPaste = { false },
        ) { ClipboardContent.Text("clipboard-only text") }

        val clipboard = assertIs<SessionRemoteIo.ClipboardSendOutcome.ClipboardUpdated>(outcome)
        assertTrue(clipboard.result.isSuccess)
        assertEquals("clipboard-only text", sent.single().text)
        assertEquals(0, pasteCalls)
    }
}
