package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.TransferDirection
import com.lumina.ui.platform.ReceivedFilesHistory
import com.lumina.ui.platform.systemConfirmsCopies
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.mergeFileTransfers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Clipboard sync and file transfers: publishing engine transfer progress into
 * the transfer slice, recording completed downloads in the app-owned received
 * files history, and the user's upload/cancel/save/dismiss actions.
 */
internal class SessionTransferController(
    private val host: SessionHost,
    private val runtime: SessionRuntime,
    private val sessionRemoteIo: SessionRemoteIo,
    private val receivedFilesHistory: ReceivedFilesHistory,
) {
    private data class PendingFileTransferUi(val owner: ProtocolEngine, val transfers: List<FileTransferProgress>)

    private val pendingFileTransferUi = MutableStateFlow<PendingFileTransferUi?>(null)
    private val localReceiptObservation = Mutex()
    private var localReceiptOwner: ProtocolEngine? = null
    private val observedLocalReceiptTokens = linkedSetOf<String>()
    private val dismissedFileTransfers = mutableSetOf<String>()

    fun start() {
        runtime.scope.launch {
            receivedFilesHistory.exportingTokens.collect { tokens ->
                host.intent {
                    if (!runtime.closed) {
                        reduce {
                            state.copy(
                                transfers = state.transfers.copy(
                                    exportingReceivedFileTokens = tokens,
                                ),
                            )
                        }
                    }
                }.join()
            }
        }
        // Exact staging cleanup stays on the control collector. Only UI publication waits
        // for Orbit, with one retained pending snapshot and at most one submitted intent.
        runtime.scope.launch(Dispatchers.Default) {
            pendingFileTransferUi.collect { pending ->
                if (pending == null) return@collect
                host.intent {
                    if (runtime.closed ||
                        runtime.engine !== pending.owner ||
                        state.connection.connectionStatus == ConnectionStatus.DISCONNECTED
                    ) {
                        return@intent
                    }
                    reduce {
                        state.copy(
                            transfers = state.transfers.copy(
                                fileTransfers = mergeFileTransfers(
                                    state.transfers.fileTransfers,
                                    pending.transfers,
                                    dismissedFileTransfers,
                                ),
                            ),
                        )
                    }
                }.join()
            }
        }
    }

    /** Engine transfer progress: staging cleanup, received-file history, then the UI snapshot. */
    suspend fun onFileTransfers(owner: ProtocolEngine, transfers: List<FileTransferProgress>) {
        sessionRemoteIo.onFileTransfers(owner, transfers)
        localReceiptObservation.withLock {
            if (!runtime.closed && runtime.engine === owner) {
                if (localReceiptOwner !== owner) {
                    localReceiptOwner = owner
                    observedLocalReceiptTokens.clear()
                }
                val current = host.container.stateFlow.value
                val attempted = receivedFilesHistory.recordCompleted(
                    current.connection.hostId,
                    current.connection.hostDisplayName,
                    transfers.filter { (it.receivedFileToken ?: it.receivedFolderToken) !in observedLocalReceiptTokens },
                    isCurrentOwner = { !runtime.closed && runtime.engine === owner },
                )
                if (!runtime.closed && runtime.engine === owner) {
                    observedLocalReceiptTokens.addAll(attempted)
                    while (observedLocalReceiptTokens.size >
                        64
                    ) {
                        observedLocalReceiptTokens.remove(observedLocalReceiptTokens.first())
                    }
                }
            }
        }
        pendingFileTransferUi.update { previous ->
            if (runtime.closed || runtime.engine !== owner) {
                previous
            } else {
                val retained = previous?.takeIf { it.owner === owner }?.transfers.orEmpty()
                PendingFileTransferUi(owner, mergeFileTransfers(retained, transfers, emptySet()))
            }
        }
    }

    fun onClipboardPreview(preview: String, showToast: Boolean) = host.intent {
        reduce {
            state.copy(
                transfers = state.transfers.copy(
                    clipboardPreview = preview,
                ),
            )
        }
        // Android 13+ shows its own copy confirmation; a second notice would double it.
        if (showToast && !systemConfirmsCopies) {
            // Short, like Chrome Remote Desktop: the text is already on this device.
            postSideEffect(SessionSideEffect.ShowToast("Copied from your computer"))
        }
    }

    fun onClipboardSyncActive(active: Boolean) = host.intent {
        reduce {
            state.copy(
                transfers = state.transfers.copy(
                    clipboardSyncActive = active,
                ),
            )
        }
    }

    fun syncClipboardToHost(text: String) = host.intent {
        if (state.connection.browserScreenViewOnly) return@intent
        runtime.engine
            ?.sendClipboard(ClipboardPayload(text = text))
            ?.onSuccess {
                postSideEffect(SessionSideEffect.ShowToast("Pasted to remote clipboard"))
            }?.onFailure { error ->
                postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Couldn’t read the clipboard. Copy it again and retry."))
            }
    }

    fun sendFromClipboard() = host.intent {
        when (val outcome = sessionRemoteIo.sendClipboardToHost(runtime.engine, state.input.permissions)) {
            SessionRemoteIo.ClipboardSendOutcome.Empty -> notifyClipboardEmpty()
            is SessionRemoteIo.ClipboardSendOutcome.TextPaste -> {
                outcome.result
                    ?.onSuccess { postSideEffect(SessionSideEffect.ShowToast("Pasted to remote")) }
                    ?.onFailure { error ->
                        postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Couldn’t paste on the other computer. Try again."))
                    }
            }
            is SessionRemoteIo.ClipboardSendOutcome.ImageTransfer -> {
                outcome.result
                    ?.onSuccess {
                        postSideEffect(SessionSideEffect.ShowToast("Sending ${outcome.fileName}…"))
                    }?.onFailure { error ->
                        postSideEffect(
                            SessionSideEffect.ShowToast(error.message ?: "Couldn’t send photo"),
                        )
                    }
            }
            SessionRemoteIo.ClipboardSendOutcome.ImageStageFailed -> {
                postSideEffect(
                    SessionSideEffect.ShowToast("Couldn’t prepare that photo for sending"),
                )
            }
        }
    }

    fun notifyClipboardEmpty() = host.intent {
        postSideEffect(
            SessionSideEffect.ShowToast(
                "Nothing to send — copy text or a photo on this device first",
            ),
        )
    }

    fun notifyFilePickerUnavailable() = host.intent {
        postSideEffect(SessionSideEffect.ShowToast("File transfer isn’t available on this device yet"))
    }

    fun notifyFileStagingFailed() = host.intent {
        postSideEffect(SessionSideEffect.ShowToast("Couldn’t prepare that file for sending"))
    }

    fun uploadFile(path: String): Job = if (runtime.closed) {
        runtime.teardownScope.launch { sessionRemoteIo.discardStagedUpload(path) }
    } else {
        host.intent {
            if (path.isBlank()) {
                postSideEffect(SessionSideEffect.ShowToast("No file selected"))
                return@intent
            }
            val fileName = sessionRemoteIo.fileNameOf(path)
            sessionRemoteIo
                .uploadFile(runtime.engine, path, state.input.permissions)
                .onSuccess {
                    postSideEffect(SessionSideEffect.ShowToast("Sending $fileName…"))
                }.onFailure { error ->
                    postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Couldn’t send file"))
                }
        }
    }

    fun cancelFileTransfer(id: String) = host.intent {
        val owner = runtime.engine ?: return@intent
        val transfer = state.transfers.fileTransfers.firstOrNull { it.transferId == id } ?: return@intent
        if (!transfer.canCancel || transfer.state.isTerminal || transfer.state == FileTransferState.Cancelling) return@intent
        reduce {
            state.copy(
                transfers = state.transfers.copy(
                    fileTransfers = state.transfers.fileTransfers.map {
                        if (it.transferId ==
                            id
                        ) {
                            it.copy(state = FileTransferState.Cancelling)
                        } else {
                            it
                        }
                    },
                ),
            )
        }
        // Native delivery is bounded but must not hold the serialized input intent queue.
        runtime.scope.launch {
            val result = try {
                owner.cancelFileTransfer(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Result.failure(error)
            }
            host.intent {
                if (runtime.closed || runtime.engine !== owner) return@intent
                result.onFailure {
                    reduce {
                        state.copy(
                            transfers = state.transfers.copy(
                                fileTransfers = state.transfers.fileTransfers.map { current ->
                                    if (current.transferId == id && current.state == FileTransferState.Cancelling) transfer else current
                                },
                            ),
                        )
                    }
                    postSideEffect(SessionSideEffect.ShowToast("Couldn’t stop this transfer. Try again."))
                }
            }
        }
    }

    fun exportReceivedFile(completionToken: String) = host.intent {
        if (runtime.closed) return@intent
        val available = state.transfers.fileTransfers.any {
            (it.receivedFileToken ?: it.receivedFolderToken) == completionToken &&
                it.state == FileTransferState.Completed &&
                it.direction == TransferDirection.DOWNLOAD
        }
        if (available) receivedFilesHistory.save(completionToken)
    }

    /** Accepted downloads are local work; recovery must not require a live remote session. */
    fun retrySavingDownloads() {
        if (runtime.closed) return
        receivedFilesHistory.retryFinishing()
    }

    fun showReceivedFiles() {
        if (runtime.closed) return
        runtime.scope.launch {
            com.lumina.ui.platform.showReceivedFiles().onFailure { error ->
                host.intent {
                    if (runtime.closed) return@intent
                    postSideEffect(SessionSideEffect.ShowToast(error.message ?: "Couldn’t open received files. Try again."))
                }
            }
        }
    }

    fun dismissFileTransfer(id: String) = host.intent {
        val transfer = state.transfers.fileTransfers.firstOrNull { it.transferId == id } ?: return@intent
        if (!transfer.state.isTerminal) return@intent
        dismissedFileTransfers.add(id)
        if (dismissedFileTransfers.size > 64) dismissedFileTransfers.remove(dismissedFileTransfers.first())
        reduce {
            state.copy(
                transfers = state.transfers.copy(
                    fileTransfers = state.transfers.fileTransfers.filterNot { it.transferId == id },
                ),
            )
        }
        (transfer.receivedFileToken ?: transfer.receivedFolderToken)?.let { token ->
            receivedFilesHistory.dismiss(token)
        }
    }
}
