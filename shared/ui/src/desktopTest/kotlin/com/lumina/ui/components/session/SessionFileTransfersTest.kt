package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.security.SessionPermissions
import com.lumina.engine.protocol.FileTransferFailure
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.TransferDirection
import com.lumina.ui.res.Res
import com.lumina.ui.res.cancel
import com.lumina.ui.res.file_transfer_retry_saving
import com.lumina.ui.res.msg_complete
import com.lumina.ui.res.msg_couldn_t_save_try_saving_again
import com.lumina.ui.res.msg_finishing
import com.lumina.ui.res.msg_finishing_download
import com.lumina.ui.res.msg_stopping
import com.lumina.ui.res.session_choose_another_file
import com.lumina.ui.res.session_open_remote_files
import com.lumina.ui.res.session_preparing
import com.lumina.ui.res.session_save_file
import com.lumina.ui.res.ui_dismiss_transfer_dd5203
import com.lumina.ui.res.ui_file_transfers_d65ed3
import com.lumina.ui.res.ui_open_received_folder_f23ca5
import com.lumina.ui.testing.l10n
import com.lumina.ui.text.isText
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.viewmodel.SessionConnectionState
import com.lumina.ui.viewmodel.SessionInputState
import com.lumina.ui.viewmodel.SessionTransferState
import com.lumina.ui.viewmodel.SessionUiState
import com.lumina.ui.viewmodel.formatFileTransferProgress
import com.lumina.ui.viewmodel.interruptFileTransfers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Real transfer-row pointer interactions; VM/native outcomes are covered by their separate caller tests. */
@OptIn(ExperimentalComposeUiApi::class)
class SessionFileTransfersTest {
    @Test
    fun acceptedLocalFinishingKeepsTruthfulOfflineCopyWithoutCancelOrSaveCapability() = fixture(
        active().copy(
            direction = TransferDirection.DOWNLOAD,
            state = FileTransferState.SavingReceivedFile,
            bytesTransferred = 4,
            totalBytes = 4,
            canCancel = false,
            receivedFileToken = null,
        ),
    ) {
        val finishing = state.transfers.fileTransfers.single()
        state = state.copy(
            connection = state.connection.copy(
                connectionStatus = ConnectionStatus.RECONNECTING,
            ),
            transfers = state.transfers.copy(
                fileTransfers = interruptFileTransfers(state.transfers.fileTransfers),
            ),
        )
        draw()
        assertEquals(finishing, state.transfers.fileTransfers.single())
        assertTrue(formatFileTransferProgress(finishing).isText(Res.string.msg_finishing_download))
        assertTrue(buttons("Cancel").isEmpty())
        assertTrue(buttons("Save file…").isEmpty())
        val retryable = finishing.copy(error = FileTransferFailure.WriteFailed)
        assertTrue(formatFileTransferProgress(retryable).isText(Res.string.msg_couldn_t_save_try_saving_again))
    }

    @Test
    fun failedLocalSavingCanBeRetriedFromTheRealTrayOfflineWithoutRemotePermissionOrAFolderReveal() {
        var state by mutableStateOf(
            SessionUiState(
                connection = SessionConnectionState(
                    connectionStatus = ConnectionStatus.DISCONNECTED,
                ),
                input = SessionInputState(
                    permissions = SessionPermissions(canFileTransfer = false),
                ),
                transfers = SessionTransferState(
                    fileTransfers = listOf(
                        active().copy(
                            direction = TransferDirection.DOWNLOAD,
                            state = FileTransferState.SavingReceivedFile,
                            error = FileTransferFailure.WriteFailed,
                            canCancel = false,
                        ),
                    ),
                ),
            ),
        )
        var localRetries = 0
        val forbidden = mutableListOf<String>()
        val scene = ImageComposeScene(640, 480, Density(1f)) {
            LuminaTheme {
                SessionFileTransferTray(
                    transfers = state.transfers,
                    connection = state.connection,
                    input = state.input,
                    expanded = true,
                    onExpandedChange = {},
                    onCancel = { forbidden += "cancel:$it" },
                    onRetryUpload = { forbidden += "upload" },
                    onRetryDownload = { forbidden += "download" },
                    onDismissTransfer = { forbidden += "dismiss:$it" },
                    onRetrySavingDownloads = { localRetries++ },
                    // Phone-like capabilities: local recovery needs neither an OS folder
                    // reveal nor a completed export token.
                    onShowReceivedFiles = null,
                    onExportReceivedFile = null,
                )
            }
        }
        var time = System.nanoTime()
        fun draw() {
            repeat(8) {
                Snapshot.sendApplyNotifications()
                time += 16_666_667L
                scene.render(time).close()
            }
        }
        fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)
        fun dialogNodes() = scene.semanticsOwners.map { descendants(it.rootSemanticsNode) }.single { nodes ->
            nodes.any { node ->
                node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == l10n(Res.string.ui_file_transfers_d65ed3) } ==
                    true
            }
        }
        try {
            draw()
            val nodes = dialogNodes()
            val retry = nodes.single { node ->
                node.config.getOrNull(SemanticsActions.OnClick) != null &&
                    descendants(node).any { child ->
                        child.config.getOrNull(SemanticsProperties.Text)?.any { it.text == l10n(Res.string.file_transfer_retry_saving) } ==
                            true
                    }
            }
            assertFalse(retry.config.contains(SemanticsProperties.Disabled))
            assertTrue(retry.boundsInRoot.height >= 48f)
            assertFalse(
                nodes.any {
                    it.config.contains(SemanticsProperties.ProgressBarRangeInfo)
                },
                "A failed local save must not look busy",
            )
            scene.sendPointerEvent(PointerEventType.Press, retry.boundsInRoot.center, type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, retry.boundsInRoot.center, type = PointerType.Touch)
            draw()
            assertEquals(1, localRetries)
            assertTrue(forbidden.isEmpty(), "Local saving cannot start another remote transfer or discard accepted bytes")
            assertEquals(FileTransferState.SavingReceivedFile, state.transfers.fileTransfers.single().state, "A request is not completion")
            state = state.copy(
                transfers = state.transfers.copy(
                    fileTransfers = state.transfers.fileTransfers.map { it.copy(error = null) },
                ),
            )
            draw()
            assertTrue(
                dialogNodes().any {
                    it.config.contains(SemanticsProperties.ProgressBarRangeInfo)
                },
                "Real pending work still shows progress",
            )
            assertFalse(
                dialogNodes().any { node ->
                    node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == l10n(Res.string.file_transfer_retry_saving) } ==
                        true
                },
            )
        } finally {
            scene.close()
        }
    }

    @Test
    fun mobileExportUsesCompletionTokenAndDisablesDuplicatePreparation() = fixture(
        active().copy(
            direction = TransferDirection.DOWNLOAD,
            state = FileTransferState.Completed,
            receivedFileToken = "received-0000000000000001",
        ),
    ) {
        tap(button(l10n(Res.string.session_save_file)))
        assertEquals(listOf("received-0000000000000001"), exportedTokens)
        val preparing = button(l10n(Res.string.session_preparing))
        assertTrue(preparing.config.contains(SemanticsProperties.Disabled))
        tap(preparing)
        assertEquals(1, exportedTokens.size)
    }

    @Test
    fun exportRequiresLocalCompletedDownloadTokenPlatformAndWorksOffline() = fixture(active()) {
        assertTrue(buttons("Save file…").isEmpty())
        state = state.copy(
            transfers = state.transfers.copy(
                fileTransfers = listOf(active().copy(state = FileTransferState.Completed)),
            ),
        )
        draw()
        assertTrue(buttons("Save file…").isEmpty())
        state =
            state.copy(
                connection = state.connection.copy(
                    connectionStatus = ConnectionStatus.RECONNECTING,
                ),
                input = state.input.copy(
                    permissions = SessionPermissions(canFileTransfer = false),
                ),
                transfers = state.transfers.copy(
                    fileTransfers = listOf(
                        active().copy(
                            direction = TransferDirection.DOWNLOAD,
                            state = FileTransferState.Completed,
                            receivedFileToken = "received-0000000000000001",
                        ),
                    ),
                ),
            )
        draw()
        assertFalse(button(l10n(Res.string.session_save_file)).config.contains(SemanticsProperties.Disabled))
        tap(button(l10n(Res.string.session_save_file)))
        assertEquals(listOf("received-0000000000000001"), exportedTokens)
        exportSupported = false
        draw()
        assertTrue(buttons("Save file…").isEmpty())
        assertEquals(1, exportedTokens.size)
    }

    @Test
    fun completedDownloadRevealsReceivedFolderWithoutOpeningIndividualFilename() = fixture(
        active().copy(direction = TransferDirection.DOWNLOAD, state = FileTransferState.Completed, fileName = "../../foreign.sh"),
    ) {
        tap(button(l10n(Res.string.ui_open_received_folder_f23ca5)))
        assertEquals(1, receivedFolderReveals)
        assertTrue(dismissals.isEmpty())
        assertEquals(FileTransferState.Completed, state.transfers.fileTransfers.single().state)
    }

    @Test
    fun receivedFolderActionNeedsCommittedDownloadAndPlatformSupport() = fixture(
        active().copy(direction = TransferDirection.DOWNLOAD),
    ) {
        assertTrue(buttons("Open received folder").isEmpty())
        for (terminal in listOf(FileTransferState.Failed, FileTransferState.Cancelled, FileTransferState.Interrupted)) {
            state = state.copy(
                transfers = state.transfers.copy(
                    fileTransfers = listOf(active().copy(direction = TransferDirection.DOWNLOAD, state = terminal)),
                ),
            )
            draw()
            assertTrue(buttons("Open received folder").isEmpty())
        }
        state = state.copy(
            transfers = state.transfers.copy(
                fileTransfers = listOf(active().copy(state = FileTransferState.Completed)),
            ),
        )
        draw()
        assertTrue(buttons("Open received folder").isEmpty(), "Completed uploads are on the other computer")
        receivedFolderSupported = false
        state =
            state.copy(
                transfers = state.transfers.copy(
                    fileTransfers = listOf(active().copy(direction = TransferDirection.DOWNLOAD, state = FileTransferState.Completed)),
                ),
            )
        draw()
        assertTrue(buttons("Open received folder").isEmpty(), "Unsupported platforms must not advertise a dead action")
        assertEquals(0, receivedFolderReveals)
    }

    @Test
    fun cancelRequestsOwnedTransferOnceAndDisablesWhileStopping() = fixture(active(canCancel = true)) {
        tap(button(l10n(Res.string.cancel)))
        assertEquals(listOf("transfer-1"), cancellations)
        assertEquals(FileTransferState.Cancelling, state.transfers.fileTransfers.single().state)
        val stopping = button(l10n(Res.string.cancel))
        assertTrue(stopping.config.contains(SemanticsProperties.Disabled))
        tap(stopping)
        assertEquals(listOf("transfer-1"), cancellations, "Disabled cancellation must not send another request")
        assertTrue(texts().any { it == l10n(Res.string.msg_stopping, "notes.txt") })
        assertTrue(dismissButtons().isEmpty(), "Pending cancellation must remain visible until a terminal result")
    }

    @Test
    fun unsupportedCancellationHasNoButtonOrCancelInvocation() = fixture(active(canCancel = false)) {
        assertTrue(buttons("Cancel").isEmpty())
        assertTrue(dismissButtons().isEmpty())
        assertTrue(buttons(l10n(Res.string.session_choose_another_file)).isEmpty())
        assertTrue(buttons(l10n(Res.string.session_open_remote_files)).isEmpty())
        assertTrue(cancellations.isEmpty())
        assertTrue(texts().any { it.startsWith("Sending notes.txt") })
    }

    @Test
    fun failedUploadRetryOpensPickerWithoutDismissingOrClaimingCompletion() = fixture(failed(TransferDirection.UPLOAD)) {
        tap(button(l10n(Res.string.session_choose_another_file)))
        assertEquals(1, uploadRetries)
        assertEquals(0, downloadRetries)
        assertEquals(FileTransferState.Failed, state.transfers.fileTransfers.single().state)
        assertTrue(dismissals.isEmpty())
        assertTrue(texts().any { it.contains("Couldn’t read this file") })
        assertTrue(buttons("Cancel").isEmpty())
    }

    @Test
    fun interruptedDownloadRetryOpensRemoteFinder() = fixture(
        failed(TransferDirection.DOWNLOAD).copy(state = FileTransferState.Interrupted, error = FileTransferFailure.Disconnected),
    ) {
        tap(button(l10n(Res.string.session_open_remote_files)))
        assertEquals(0, uploadRetries)
        assertEquals(1, downloadRetries)
        assertEquals(FileTransferState.Interrupted, state.transfers.fileTransfers.single().state)
        assertTrue(dismissals.isEmpty())
    }

    @Test
    fun disconnectedFailureCanBeDismissedButCannotRetry() = fixture(failed(TransferDirection.UPLOAD)) {
        state = state.copy(
            connection = state.connection.copy(
                connectionStatus = ConnectionStatus.DISCONNECTED,
            ),
        )
        draw()
        assertTrue(buttons(l10n(Res.string.session_choose_another_file)).isEmpty())
        assertTrue(buttons(l10n(Res.string.session_open_remote_files)).isEmpty())
        tap(dismissButtons().single())
        assertEquals(listOf("transfer-1"), dismissals)
        assertTrue(state.transfers.fileTransfers.isEmpty())
        assertEquals(0, uploadRetries)
        assertEquals(0, downloadRetries)
    }

    @Test
    fun fullByteCountStillWaitsForReceiverBeforeTerminalDismissal() = fixture(
        active(canCancel = false).copy(bytesTransferred = 100, totalBytes = 100),
    ) {
        assertTrue(texts().any { it.contains("100%") })
        assertFalse(texts().any { it.contains("Complete") })
        assertTrue(dismissButtons().isEmpty())
        state = state.copy(
            transfers = state.transfers.copy(
                fileTransfers = state.transfers.fileTransfers.map { it.copy(state = FileTransferState.WaitingForReceiver) },
            ),
        )
        draw()
        assertTrue(l10n(Res.string.msg_finishing, "notes.txt") in texts())
        assertTrue(dismissButtons().isEmpty())
        state = state.copy(
            transfers = state.transfers.copy(
                fileTransfers = state.transfers.fileTransfers.map { it.copy(state = FileTransferState.Completed) },
            ),
        )
        draw()
        assertTrue(l10n(Res.string.msg_complete, "notes.txt") in texts())
        tap(dismissButtons().single())
        assertEquals(listOf("transfer-1"), dismissals)
        assertTrue(state.transfers.fileTransfers.isEmpty())
    }

    @Test
    fun dismissTargetsTheSelectedTerminalTransferAndRetainsOtherHistory() = fixture(
        failed(TransferDirection.UPLOAD).copy(transferId = "failed-file"),
    ) {
        state = state.copy(
            transfers = state.transfers.copy(
                fileTransfers = listOf(
                    active().copy(transferId = "completed-file", state = FileTransferState.Completed, fileName = "complete.txt"),
                    state.transfers.fileTransfers.single(),
                ),
            ),
        )
        draw()
        val dismissButtons = dismissButtons()
        assertEquals(2, dismissButtons.size)
        tap(dismissButtons.maxBy { it.boundsInRoot.center.y })
        assertEquals(listOf("failed-file"), dismissals)
        assertEquals(listOf("completed-file"), state.transfers.fileTransfers.map { it.transferId })
        assertTrue(l10n(Res.string.msg_complete, "complete.txt") in texts())
    }

    @Test
    fun longFilenameAtLargeFontKeepsRetryAndDismissVisibleAndFullStatusAccessible() {
        val filename = "VeryLongRemoteFilename".repeat(12).take(250) + ".txt"
        fixture(
            failed(TransferDirection.UPLOAD).copy(fileName = filename, error = FileTransferFailure.PermissionDenied),
            width = 320,
            height = 280,
            fontScale = 1.5f,
        ) {
            assertTrue(texts().any { filename in it }, "Ellipsis must retain the complete accessible status")
            val retry = button(l10n(Res.string.session_choose_another_file))
            val dismiss = dismissButtons().single()
            for (action in listOf(retry, dismiss)) {
                val bounds = action.boundsInRoot
                assertTrue(bounds.height >= 48f, "Actions retain their full touch target")
                assertTrue(bounds.top >= 0f && bounds.bottom <= 280f, "Actions stay visible within the transfer viewport")
            }
            tap(retry)
            assertEquals(1, uploadRetries)
            tap(dismissButtons().single())
            assertEquals(listOf("transfer-1"), dismissals)
        }
    }

    private fun active(canCancel: Boolean = false) = FileTransferProgress(
        transferId = "transfer-1",
        bytesTransferred = 20,
        totalBytes = 100,
        fileName = "notes.txt",
        canCancel = canCancel,
    )

    private fun failed(direction: TransferDirection) = active().copy(
        state = FileTransferState.Failed,
        error = FileTransferFailure.SourceReadFailed,
        direction = direction,
    )

    private fun fixture(
        transfer: FileTransferProgress,
        width: Int = 640,
        height: Int = 320,
        fontScale: Float = 1f,
        block: Fixture.() -> Unit,
    ) {
        val fixture = Fixture(transfer, width, height, fontScale)
        try {
            fixture.draw()
            fixture.block()
        } finally {
            fixture.scene.close()
        }
    }

    private class Fixture(transfer: FileTransferProgress, width: Int, height: Int, fontScale: Float) {
        var state by mutableStateOf(
            SessionUiState(
                connection = SessionConnectionState(
                    connectionStatus = ConnectionStatus.CONNECTED,
                ),
                transfers = SessionTransferState(
                    fileTransfers = listOf(transfer),
                ),
            ),
        )
        val cancellations = mutableListOf<String>()
        val dismissals = mutableListOf<String>()
        var uploadRetries = 0
        var downloadRetries = 0
        val exportedTokens = mutableListOf<String>()
        var exportSupported by mutableStateOf(true)
        var receivedFolderReveals = 0
        var receivedFolderSupported by mutableStateOf(true)
        val scene = ImageComposeScene(width, height, Density(1f, fontScale)) {
            LuminaTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                    SessionFileTransfers(
                        transfers = state.transfers,
                        connection = state.connection,
                        input = state.input,
                        onCancel = { id ->
                            cancellations += id
                            state = state.copy(
                                transfers = state.transfers.copy(
                                    fileTransfers = state.transfers.fileTransfers.map {
                                        if (it.transferId == id) it.copy(state = FileTransferState.Cancelling) else it
                                    },
                                ),
                            )
                        },
                        onRetryUpload = { uploadRetries++ },
                        onRetryDownload = { downloadRetries++ },
                        onDismiss = { id ->
                            dismissals += id
                            state = state.copy(
                                transfers = state.transfers.copy(
                                    fileTransfers = state.transfers.fileTransfers.filterNot { it.transferId == id },
                                ),
                            )
                        },
                        onExportReceivedFile = if (exportSupported) {
                            { token ->
                                exportedTokens += token
                                state = state.copy(
                                    transfers = state.transfers.copy(
                                        exportingReceivedFileTokens = state.transfers.exportingReceivedFileTokens + token,
                                    ),
                                )
                            }
                        } else {
                            null
                        },
                        onShowReceivedFiles = if (receivedFolderSupported) {
                            { receivedFolderReveals++ }
                        } else {
                            null
                        },
                    )
                }
            }
        }
        private var frameTime = System.nanoTime()

        fun draw() {
            repeat(4) {
                Snapshot.sendApplyNotifications()
                frameTime += 16_666_667L
                scene.render(frameTime)
            }
        }

        fun tap(node: SemanticsNode) {
            val point = node.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Touch)
            scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Touch)
            draw()
        }

        private fun descendants(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::descendants)

        private fun nodes() = scene.semanticsOwners.flatMap { descendants(it.rootSemanticsNode) }

        fun texts() = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }.map { it.text }

        fun buttons(label: String) = nodes().filter { node ->
            node.config.getOrNull(SemanticsActions.OnClick) != null &&
                descendants(node).any { it.config.getOrNull(SemanticsProperties.Text)?.any { text -> text.text == label } == true }
        }

        fun button(label: String) = buttons(label).single()

        fun dismissButtons() = nodes().filter { node ->
            node.config.getOrNull(SemanticsActions.OnClick) != null &&
                descendants(node).any {
                    it.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(l10n(Res.string.ui_dismiss_transfer_dd5203)) ==
                        true
                }
        }
    }
}
