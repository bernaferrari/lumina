package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.TransportType
import com.lumina.domain.security.allowsClipboard
import com.lumina.domain.security.allowsFileTransfer
import com.lumina.engine.protocol.ClipboardPayload
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.ProtocolEngine
import com.lumina.engine.protocol.TransferDirection
import com.lumina.ui.platform.ReceivedFilesHistory
import com.lumina.ui.platform.systemConfirmsCopies
import com.lumina.ui.res.Res
import com.lumina.ui.res.clipboard_image_too_large
import com.lumina.ui.res.msg_copied_from_your_computer
import com.lumina.ui.res.msg_couldn_t_open_received_files_try
import com.lumina.ui.res.msg_couldn_t_paste_on_the_other
import com.lumina.ui.res.msg_couldn_t_prepare_that_file_for
import com.lumina.ui.res.msg_couldn_t_prepare_that_photo_for
import com.lumina.ui.res.msg_couldn_t_read_the_clipboard_copy
import com.lumina.ui.res.msg_couldn_t_send_file
import com.lumina.ui.res.msg_couldn_t_send_photo
import com.lumina.ui.res.msg_couldn_t_stop_this_transfer_try
import com.lumina.ui.res.msg_file_transfer_isn_t_available_on
import com.lumina.ui.res.msg_no_file_selected
import com.lumina.ui.res.msg_nothing_to_send_copy_text_or
import com.lumina.ui.res.msg_pasted_to_remote
import com.lumina.ui.res.msg_pasted_to_remote_clipboard
import com.lumina.ui.res.msg_sending_3
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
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

    fun onClipboardPreview(preview: UiText, showToast: Boolean) = host.intent {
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
            postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_copied_from_your_computer)))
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
        if (state.connection.browserScreenViewOnly || !state.input.permissions.allowsClipboard() || runtime.foregroundLease() == null) return@intent
        runtime.engine
            ?.sendClipboard(ClipboardPayload(text = text))
            ?.onSuccess {
                postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_pasted_to_remote_clipboard)))
            }?.onFailure { error ->
                postSideEffect(
                    SessionSideEffect.ShowToast(
                        error.message?.let(::verbatim) ?: uiText(Res.string.msg_couldn_t_read_the_clipboard_copy),
                    ),
                )
            }
    }

    fun sendFromClipboard() = host.intent {
        val foreground = runtime.foregroundLease() ?: return@intent
        val engine = runtime.engine?.takeIf { it.isConnected } ?: return@intent
        val generation = engine.sessionGeneration
        fun stillAllowed() = runtime.foregroundLease() === foreground &&
            runtime.engine === engine &&
            engine.isConnected &&
            engine.sessionGeneration == generation &&
            host.container.stateFlow.value.input.permissions.allowsClipboard()
        val outcome = sessionRemoteIo.sendClipboardToHost(engine, state.input.permissions, ::stillAllowed)
        if (!stillAllowed()) return@intent
        when (outcome) {
            SessionRemoteIo.ClipboardSendOutcome.Interrupted -> Unit
            SessionRemoteIo.ClipboardSendOutcome.Empty -> notifyClipboardEmpty()
            is SessionRemoteIo.ClipboardSendOutcome.TextPaste -> {
                outcome.result
                    ?.onSuccess { postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_pasted_to_remote))) }
                    ?.onFailure { error ->
                        postSideEffect(
                            SessionSideEffect.ShowToast(
                                error.message?.let(::verbatim) ?: uiText(Res.string.msg_couldn_t_paste_on_the_other),
                            ),
                        )
                    }
            }
            is SessionRemoteIo.ClipboardSendOutcome.ImageClipboard -> {
                outcome.result
                    .onSuccess { postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_pasted_to_remote_clipboard))) }
                    .onFailure { error ->
                        postSideEffect(
                            SessionSideEffect.ShowToast(error.message?.let(::verbatim) ?: uiText(Res.string.msg_couldn_t_send_photo)),
                        )
                    }
            }
            is SessionRemoteIo.ClipboardSendOutcome.ImageTransfer -> {
                outcome.result
                    ?.onSuccess {
                        postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_sending_3, outcome.fileName)))
                    }?.onFailure { error ->
                        postSideEffect(
                            SessionSideEffect.ShowToast(error.message?.let(::verbatim) ?: uiText(Res.string.msg_couldn_t_send_photo)),
                        )
                    }
            }
            SessionRemoteIo.ClipboardSendOutcome.ImageTooLarge ->
                postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.clipboard_image_too_large)))
            SessionRemoteIo.ClipboardSendOutcome.ImageStageFailed -> {
                postSideEffect(
                    SessionSideEffect.ShowToast(uiText(Res.string.msg_couldn_t_prepare_that_photo_for)),
                )
            }
        }
    }

    fun notifyClipboardEmpty() = host.intent {
        postSideEffect(
            SessionSideEffect.ShowToast(
                uiText(Res.string.msg_nothing_to_send_copy_text_or),
            ),
        )
    }

    fun notifyFilePickerUnavailable() = host.intent {
        postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_file_transfer_isn_t_available_on)))
    }

    fun notifyFileStagingFailed() = host.intent {
        postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_couldn_t_prepare_that_file_for)))
    }

    data class UploadOwner(val engine: ProtocolEngine, val generation: Long, val foregroundLease: Any)

    fun currentUploadOwner(): UploadOwner? {
        val foreground = runtime.foregroundLease() ?: return null
        val engine = runtime.engine?.takeIf { it.isConnected } ?: return null
        if (engine.transport == TransportType.GLIFF) return null
        if (!host.container.stateFlow.value.input.permissions.allowsFileTransfer()) return null
        return UploadOwner(engine, engine.sessionGeneration, foreground)
    }

    fun uploadFile(path: String, owner: UploadOwner? = currentUploadOwner()): Job = if (runtime.closed) {
        runtime.teardownScope.launch { sessionRemoteIo.discardStagedUpload(path) }
    } else {
        host.intent {
            if (path.isBlank()) {
                postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_no_file_selected)))
                return@intent
            }
            if (owner == null || currentUploadOwner() != owner) {
                sessionRemoteIo.discardStagedUpload(path)
                postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_couldn_t_send_file)))
                return@intent
            }
            val fileName = sessionRemoteIo.fileNameOf(path)
            sessionRemoteIo
                .uploadFile(owner.engine, path, state.input.permissions) { currentUploadOwner() == owner }
                .onSuccess {
                    postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_sending_3, fileName)))
                }.onFailure { error ->
                    postSideEffect(SessionSideEffect.ShowToast(error.message?.let(::verbatim) ?: uiText(Res.string.msg_couldn_t_send_file)))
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
                    postSideEffect(SessionSideEffect.ShowToast(uiText(Res.string.msg_couldn_t_stop_this_transfer_try)))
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
                    postSideEffect(
                        SessionSideEffect.ShowToast(
                            (error as? com.lumina.ui.platform.ReceivedFilesRevealFailure)?.text
                                ?: error.message?.let(::verbatim)
                                ?: uiText(Res.string.msg_couldn_t_open_received_files_try),
                        ),
                    )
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
