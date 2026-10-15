package com.lumina.ui.viewmodel.session

import com.lumina.domain.security.SessionPermissions
import com.lumina.domain.security.allowsClipboard
import com.lumina.domain.security.allowsFileTransfer
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.protocol.RemoteFileEntry
import com.lumina.engine.protocol.TransferDirection
import com.lumina.ui.platform.ClipboardContent
import com.lumina.ui.platform.discardUnclaimedStagedTransfer
import com.lumina.ui.platform.readClipboardContent
import com.lumina.ui.platform.stageClipboardImageForTransfer
import org.koin.core.annotation.Factory

/**
 * Remote finder + file/clipboard transfer engine operations (no Orbit/UI). Each
 * operation consults the viewer-side [SessionPermissions] profile before
 * dispatching, so a watch-only / restricted viewer never starts a transfer.
 */
@Factory
class SessionRemoteIo {
    private val staging = SessionFileStaging()

    suspend fun onFileTransfers(owner: ProtocolEngine, snapshot: List<FileTransferProgress>) = staging.onTransfers(owner, snapshot)

    suspend fun retireEngine(owner: ProtocolEngine, retryPendingDeletes: Boolean = false) = staging.retire(owner, retryPendingDeletes)

    suspend fun discardStagedUpload(path: String) = discardUnclaimedStagedTransfer(path)

    private suspend fun sendFile(
        engine: ProtocolEngine?,
        path: String,
        permissions: SessionPermissions,
        remoteDirectory: String? = null,
    ): Result<FileTransferHandle> {
        if (path.isBlank() || !permissions.allowsFileTransfer() || engine == null) {
            discardUnclaimedStagedTransfer(path)
            return Result.failure(
                when {
                    path.isBlank() -> IllegalArgumentException("No file selected")
                    !permissions.allowsFileTransfer() -> IllegalStateException("File transfer is disabled")
                    else -> IllegalStateException("Session is not connected")
                },
            )
        }
        val generation = engine.sessionGeneration
        return staging.send(engine, path) {
            if (!engine.isConnected || engine.sessionGeneration != generation) {
                return@send Result.failure(IllegalStateException("Connection interrupted. Reconnect to send the file."))
            }
            if (remoteDirectory != null) {
                engine.uploadFileToRemote(path, remoteDirectory)
            } else {
                engine.requestFileTransfer(FileTransferRequest(path, TransferDirection.UPLOAD))
            }
        }
    }

    suspend fun listDirectory(engine: ProtocolEngine?, path: String, permissions: SessionPermissions): Result<RemoteDirectoryListing> {
        if (!permissions.allowsFileTransfer()) {
            return Result.success(
                RemoteDirectoryListing(
                    currentPath = path,
                    error = "File transfer is disabled",
                ),
            )
        }
        val protocolEngine =
            engine
                ?: return Result.success(
                    RemoteDirectoryListing(
                        currentPath = path,
                        error = "Connect to a computer first",
                    ),
                )
        return protocolEngine.listRemoteDirectory(path)
    }

    suspend fun downloadFile(
        engine: ProtocolEngine?,
        entry: RemoteFileEntry,
        permissions: SessionPermissions,
    ): Result<FileTransferHandle>? {
        if (entry.isDirectory) return Result.failure(IllegalArgumentException("Remote entry is a directory"))
        if (!permissions.allowsFileTransfer()) return Result.failure(IllegalStateException("File transfer is disabled"))
        val protocolEngine = engine ?: return Result.failure(IllegalStateException("Session is not connected"))
        return protocolEngine.downloadRemoteFile(entry.path)
    }

    suspend fun downloadFolder(
        engine: ProtocolEngine?,
        entry: RemoteFileEntry,
        permissions: SessionPermissions,
    ): Result<FileTransferHandle> {
        if (!entry.isDirectory) return Result.failure(IllegalArgumentException("Select a folder"))
        if (!permissions.allowsFileTransfer()) return Result.failure(IllegalStateException("File transfer is disabled"))
        val owner = engine?.takeIf { it.isConnected } ?: return Result.failure(IllegalStateException("Session is not connected"))
        return owner.downloadRemoteFolder(entry.path)
    }

    /** User-selected folders are held source roots, never staged disposable file snapshots. */
    suspend fun uploadFolder(
        engine: ProtocolEngine?,
        path: String,
        destination: String,
        permissions: SessionPermissions,
    ): Result<FileTransferHandle> {
        if (!permissions.allowsFileTransfer()) return Result.failure(IllegalStateException("File transfer is disabled"))
        if (path.isBlank() || destination.isBlank()) return Result.failure(IllegalArgumentException("Select a folder and destination"))
        val owner = engine?.takeIf { it.isConnected } ?: return Result.failure(IllegalStateException("Session is not connected"))
        return owner.uploadFolderToRemote(path, destination)
    }

    suspend fun uploadToFinder(
        engine: ProtocolEngine?,
        localPath: String,
        remoteDir: String?,
        permissions: SessionPermissions,
    ): Result<FileTransferHandle>? = sendFile(engine, localPath, permissions, remoteDir)

    suspend fun uploadFile(engine: ProtocolEngine?, path: String, permissions: SessionPermissions): Result<FileTransferHandle> =
        sendFile(engine, path, permissions)

    fun fileNameOf(path: String): String = path.substringAfterLast('/').substringAfterLast('\\')

    suspend fun sendClipboardToHost(engine: ProtocolEngine?, permissions: SessionPermissions): ClipboardSendOutcome {
        if (!permissions.allowsClipboard()) return ClipboardSendOutcome.Empty
        return when (val content = readClipboardContent()) {
            is ClipboardContent.Text -> {
                val text = content.value
                if (text.isEmpty()) {
                    ClipboardSendOutcome.Empty
                } else {
                    val result = engine?.sendPasteText(text)
                    ClipboardSendOutcome.TextPaste(result)
                }
            }
            is ClipboardContent.Image -> {
                val staged = stageClipboardImageForTransfer(content)
                staged.fold(
                    onSuccess = { path ->
                        val fileName = fileNameOf(path)
                        val transfer =
                            sendFile(engine, path, permissions)
                        ClipboardSendOutcome.ImageTransfer(fileName, transfer)
                    },
                    onFailure = { ClipboardSendOutcome.ImageStageFailed },
                )
            }
            null -> ClipboardSendOutcome.Empty
        }
    }

    sealed class ClipboardSendOutcome {
        data object Empty : ClipboardSendOutcome()

        data class TextPaste(val result: Result<Unit>?) : ClipboardSendOutcome()

        data class ImageTransfer(val fileName: String, val result: Result<FileTransferHandle>?) : ClipboardSendOutcome()

        data object ImageStageFailed : ClipboardSendOutcome()
    }
}
