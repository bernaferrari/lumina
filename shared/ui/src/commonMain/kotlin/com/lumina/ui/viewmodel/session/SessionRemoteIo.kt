package com.lumina.ui.viewmodel.session

import com.lumina.domain.security.SessionPermissions
import com.lumina.domain.security.allowsClipboard
import com.lumina.domain.security.allowsFileTransfer
import com.lumina.engine.protocol.FileTransferHandle
import com.lumina.engine.protocol.FileTransferRequest
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.RemoteDirectoryListing
import com.lumina.engine.protocol.RemoteFileEntry
import com.lumina.engine.protocol.TransferDirection
import com.lumina.ui.platform.ClipboardContent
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

    suspend fun uploadToFinder(
        engine: ProtocolEngine?,
        localPath: String,
        remoteDir: String?,
        permissions: SessionPermissions,
    ): Result<FileTransferHandle>? {
        if (localPath.isBlank()) return Result.failure(IllegalArgumentException("No file selected"))
        if (!permissions.allowsFileTransfer()) return Result.failure(IllegalStateException("File transfer is disabled"))
        val protocolEngine = engine ?: return Result.failure(IllegalStateException("Session is not connected"))
        return if (remoteDir != null) {
            protocolEngine.uploadFileToRemote(localPath, remoteDir)
        } else {
            protocolEngine.requestFileTransfer(
                FileTransferRequest(path = localPath, direction = TransferDirection.UPLOAD),
            )
        }
    }

    suspend fun uploadFile(engine: ProtocolEngine?, path: String, permissions: SessionPermissions): Result<FileTransferHandle>? {
        if (path.isBlank()) return Result.failure(IllegalArgumentException("No file selected"))
        if (!permissions.allowsFileTransfer()) return Result.failure(IllegalStateException("File transfer is disabled"))
        val protocolEngine = engine ?: return Result.failure(IllegalStateException("Session is not connected"))
        return protocolEngine.requestFileTransfer(
            FileTransferRequest(path = path, direction = TransferDirection.UPLOAD),
        )
    }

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
                            engine?.requestFileTransfer(
                                FileTransferRequest(path = path, direction = TransferDirection.UPLOAD),
                            )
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
