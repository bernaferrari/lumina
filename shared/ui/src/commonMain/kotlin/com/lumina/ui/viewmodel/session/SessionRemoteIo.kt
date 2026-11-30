package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.TransportType
import com.lumina.domain.security.SessionPermissions
import com.lumina.domain.security.allowsClipboard
import com.lumina.domain.security.allowsFileTransfer
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.protocol.RemoteFileEntry
import com.lumina.engine.protocol.TransferDirection
import com.lumina.ui.platform.ClipboardContent
import com.lumina.ui.platform.ClipboardImageTooLargeException
import com.lumina.ui.platform.discardUnclaimedStagedTransfer
import com.lumina.ui.platform.readClipboardContentForTransfer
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
        stillAllowed: () -> Boolean = { true },
    ): Result<FileTransferHandle> {
        if (path.isBlank() || !permissions.allowsFileTransfer() || engine == null) {
            discardUnclaimedStagedTransfer(path)
            return Result.failure(
                when {
                    path.isBlank() -> TransferRefusedException(TransferRefusal.NO_FILE_SELECTED)
                    !permissions.allowsFileTransfer() -> TransferRefusedException(TransferRefusal.FILE_TRANSFER_DISABLED)
                    else -> TransferRefusedException(TransferRefusal.NOT_CONNECTED)
                },
            )
        }
        val generation = engine.sessionGeneration
        return staging.send(engine, path) {
            if (!stillAllowed() || !engine.isConnected || engine.sessionGeneration != generation) {
                return@send Result.failure(TransferRefusedException(TransferRefusal.CONNECTION_INTERRUPTED))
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
                    error = FinderError.FILE_TRANSFER_DISABLED.code,
                ),
            )
        }
        val protocolEngine =
            engine
                ?: return Result.success(
                    RemoteDirectoryListing(
                        currentPath = path,
                        error = FinderError.NOT_CONNECTED.code,
                    ),
                )
        return protocolEngine.listRemoteDirectory(path)
    }

    suspend fun downloadFile(
        engine: ProtocolEngine?,
        entry: RemoteFileEntry,
        permissions: SessionPermissions,
    ): Result<FileTransferHandle>? {
        if (entry.isDirectory) return Result.failure(TransferRefusedException(TransferRefusal.ENTRY_IS_A_FOLDER))
        if (!permissions.allowsFileTransfer()) return Result.failure(TransferRefusedException(TransferRefusal.FILE_TRANSFER_DISABLED))
        val protocolEngine = engine ?: return Result.failure(TransferRefusedException(TransferRefusal.NOT_CONNECTED))
        return protocolEngine.downloadRemoteFile(entry.path)
    }

    suspend fun downloadFolder(
        engine: ProtocolEngine?,
        entry: RemoteFileEntry,
        permissions: SessionPermissions,
    ): Result<FileTransferHandle> {
        if (!entry.isDirectory) return Result.failure(TransferRefusedException(TransferRefusal.SELECT_A_FOLDER))
        if (!permissions.allowsFileTransfer()) return Result.failure(TransferRefusedException(TransferRefusal.FILE_TRANSFER_DISABLED))
        val owner = engine?.takeIf { it.isConnected } ?: return Result.failure(TransferRefusedException(TransferRefusal.NOT_CONNECTED))
        return owner.downloadRemoteFolder(entry.path)
    }

    /** User-selected folders are held source roots, never staged disposable file snapshots. */
    suspend fun uploadFolder(
        engine: ProtocolEngine?,
        path: String,
        destination: String,
        permissions: SessionPermissions,
    ): Result<FileTransferHandle> {
        if (!permissions.allowsFileTransfer()) return Result.failure(TransferRefusedException(TransferRefusal.FILE_TRANSFER_DISABLED))
        if (path.isBlank() ||
            destination.isBlank()
        ) {
            return Result.failure(TransferRefusedException(TransferRefusal.SELECT_FOLDER_AND_DESTINATION))
        }
        val owner = engine?.takeIf { it.isConnected } ?: return Result.failure(TransferRefusedException(TransferRefusal.NOT_CONNECTED))
        return owner.uploadFolderToRemote(path, destination)
    }

    suspend fun uploadToFinder(
        engine: ProtocolEngine?,
        localPath: String,
        remoteDir: String?,
        permissions: SessionPermissions,
        stillAllowed: () -> Boolean = { true },
    ): Result<FileTransferHandle>? = sendFile(engine, localPath, permissions, remoteDir, stillAllowed)

    suspend fun uploadFile(
        engine: ProtocolEngine?,
        path: String,
        permissions: SessionPermissions,
        stillAllowed: () -> Boolean = {
            true
        },
    ): Result<FileTransferHandle> = sendFile(engine, path, permissions, stillAllowed = stillAllowed)

    fun fileNameOf(path: String): String = path.substringAfterLast('/').substringAfterLast('\\')

    suspend fun sendClipboardToHost(
        engine: ProtocolEngine?,
        permissions: SessionPermissions,
        stillAllowed: () -> Boolean,
        readContent: suspend () -> ClipboardContent? = ::readClipboardContentForTransfer,
    ): ClipboardSendOutcome {
        if (!permissions.allowsClipboard()) return ClipboardSendOutcome.Empty
        val content = try {
            readContent()
        } catch (_: ClipboardImageTooLargeException) {
            return ClipboardSendOutcome.ImageTooLarge
        }
        if (!stillAllowed()) return ClipboardSendOutcome.Interrupted
        return when (content) {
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
                if (engine?.transport == TransportType.GLIFF) {
                    val payload = ClipboardPayload(imageBytes = content.bytes, imageMimeType = content.mimeType)
                    return ClipboardSendOutcome.ImageClipboard(engine.sendClipboard(payload))
                }
                val staged = stageClipboardImageForTransfer(content)
                staged.fold(
                    onSuccess = { path ->
                        val fileName = fileNameOf(path)
                        val transfer =
                            sendFile(engine, path, permissions, stillAllowed = stillAllowed)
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
        data object Interrupted : ClipboardSendOutcome()

        data class TextPaste(val result: Result<Unit>?) : ClipboardSendOutcome()

        data class ImageTransfer(val fileName: String, val result: Result<FileTransferHandle>?) : ClipboardSendOutcome()

        data class ImageClipboard(val result: Result<Unit>) : ClipboardSendOutcome()

        data object ImageStageFailed : ClipboardSendOutcome()
        data object ImageTooLarge : ClipboardSendOutcome()
    }
}

/** Why a local guard refused a transfer before anything reached the computer. */
enum class TransferRefusal {
    NO_FILE_SELECTED,
    FILE_TRANSFER_DISABLED,
    NOT_CONNECTED,
    CONNECTION_INTERRUPTED,
    ENTRY_IS_A_FOLDER,
    SELECT_A_FOLDER,
    SELECT_FOLDER_AND_DESTINATION,
}

/** A transfer the session refused locally; [refusal] says why, the UI owns the wording. */
class TransferRefusedException(val refusal: TransferRefusal) : IllegalStateException(refusal.name)

/**
 * Why the remote file browser shows no listing. Stored as [RemoteDirectoryListing.error]
 * (an engine field) by [code]; the browser maps it back to copy with [finderErrorOf].
 */
enum class FinderError(val code: String) {
    FILE_TRANSFER_DISABLED("finder:file_transfer_disabled"),
    NOT_CONNECTED("finder:not_connected"),
    CONNECTION_INTERRUPTED("finder:connection_interrupted"),
    COULD_NOT_OPEN("finder:could_not_open"),
}

/** The [FinderError] a listing error code stands for, or null for an unknown code. */
fun finderErrorOf(code: String?): FinderError? = FinderError.entries.firstOrNull { it.code == code }
