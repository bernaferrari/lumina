package com.lumina.ui.viewmodel.session

import com.lumina.domain.security.SessionPermissions
import com.lumina.engine.protocol.RemoteFileEntry
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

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

        val error = assertIs<IllegalStateException>(assertNotNull(outcome).exceptionOrNull())
        assertEquals("File transfer is disabled", error.message)
    }

    @Test
    fun downloadFileSurfacesDirectoryEntriesAsFailure() = runBlocking {
        val directory = fileEntry.copy(name = "docs", path = "/remote/docs", isDirectory = true)

        val outcome = SessionRemoteIo().downloadFile(engine = null, entry = directory, permissions = SessionPermissions())

        val error = assertIs<IllegalArgumentException>(assertNotNull(outcome).exceptionOrNull())
        assertEquals("Remote entry is a directory", error.message)
    }

    @Test
    fun downloadFileSurfacesMissingEngineAsFailure() = runBlocking {
        val outcome = SessionRemoteIo().downloadFile(engine = null, entry = fileEntry, permissions = SessionPermissions())

        val error = assertIs<IllegalStateException>(assertNotNull(outcome).exceptionOrNull())
        assertEquals("Session is not connected", error.message)
    }

    @Test
    fun uploadToFinderSurfacesDeniedPermissionsAsFailure() = runBlocking {
        val outcome =
            SessionRemoteIo()
                .uploadToFinder(engine = null, localPath = "/tmp/photo.png", remoteDir = null, permissions = fileTransferDenied)

        val error = assertIs<IllegalStateException>(assertNotNull(outcome).exceptionOrNull())
        assertEquals("File transfer is disabled", error.message)
    }

    @Test
    fun uploadToFinderSurfacesBlankPathAsFailure() = runBlocking {
        val outcome = SessionRemoteIo().uploadToFinder(engine = null, localPath = "", remoteDir = null, permissions = SessionPermissions())

        val error = assertIs<IllegalArgumentException>(assertNotNull(outcome).exceptionOrNull())
        assertEquals("No file selected", error.message)
    }

    @Test
    fun uploadToFinderSurfacesMissingEngineAsFailure() = runBlocking {
        val outcome =
            SessionRemoteIo()
                .uploadToFinder(engine = null, localPath = "/tmp/photo.png", remoteDir = "/remote", permissions = SessionPermissions())

        val error = assertIs<IllegalStateException>(assertNotNull(outcome).exceptionOrNull())
        assertEquals("Session is not connected", error.message)
    }

    @Test fun deniedFolderUploadNeverRetiresChosenSourceAsDisposableStaging() = runBlocking {
        val root = java.nio.file.Files.createTempDirectory("lumina-chosen-folder-")
        val original = root.resolve("keep ü 🦀.txt")
        java.nio.file.Files.writeString(original, "user original")
        try {
            val result = SessionRemoteIo().uploadFolder(null, root.toString(), "/remote", fileTransferDenied)
            assertEquals("File transfer is disabled", result.exceptionOrNull()?.message)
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
        assertEquals("File transfer is disabled", io.downloadFolder(null, folder, fileTransferDenied).exceptionOrNull()?.message)
        assertIs<IllegalArgumentException>(io.downloadFolder(null, fileEntry, SessionPermissions()).exceptionOrNull())
        assertEquals("Session is not connected", io.downloadFolder(null, folder, SessionPermissions()).exceptionOrNull()?.message)
    }
}
