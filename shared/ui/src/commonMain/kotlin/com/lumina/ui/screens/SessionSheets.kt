package com.lumina.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.lumina.ui.components.LuminaDisplayPickerSheet
import com.lumina.ui.components.LuminaRemoteFinderSheet
import com.lumina.ui.components.LuminaRemoteKeyboardSheet
import com.lumina.ui.components.LuminaTouchBarSheet
import com.lumina.ui.components.session.SessionAuthDialogs
import com.lumina.ui.components.session.SessionChatSheet
import com.lumina.ui.components.session.SessionPermissionDialog
import com.lumina.ui.components.session.SessionTunnelSheet
import com.lumina.ui.platform.canExportReceivedFolder
import com.lumina.ui.res.*
import com.lumina.ui.viewmodel.SessionViewModel

/**
 * The session's sheets and dialogs: keyboard, Touch Bar, authentication, permission,
 * remote files, display picker, chat and tunnels. Each collects only the slices it shows.
 */
@Composable
internal fun SessionSheets(viewModel: SessionViewModel, pickFileForFinder: () -> Unit, chooseFolderForFinder: () -> Unit) {
    val input by viewModel.inputState.collectAsState()
    val transfers by viewModel.transferState.collectAsState()
    val display by viewModel.displayState.collectAsState()
    val tools by viewModel.toolsState.collectAsState()
    LuminaRemoteKeyboardSheet(
        visible = input.keyboardSheetVisible,
        onDismiss = { viewModel.closeKeyboardSheet() },
        onSendText = { text, mode -> viewModel.sendRemoteText(text, mode) },
        onReadClipboard = {
            when (
                val content =
                    com.lumina.ui.platform
                        .readClipboardContent()
            ) {
                is com.lumina.ui.platform.ClipboardContent.Text -> content.value
                else -> null
            }
        },
        onSendSpecialKey = { key -> viewModel.sendRemoteSpecialKey(key) },
    )

    LuminaTouchBarSheet(
        visible = input.touchBarSheetVisible,
        onDismiss = { viewModel.closeTouchBarSheet() },
        onSendSpecialKey = { key -> viewModel.sendRemoteSpecialKey(key) },
    )

    SessionAuthDialogs(viewModel = viewModel)
    SessionPermissionDialog(
        pending = input.pendingPermissionRequest,
        onAllowOnce = { viewModel.respondToPermissionRequest(granted = true, always = false) },
        onAllowAlways = { viewModel.respondToPermissionRequest(granted = true, always = true) },
        onDeny = { viewModel.respondToPermissionRequest(granted = false, always = false) },
    )

    LuminaRemoteFinderSheet(
        visible = transfers.finderVisible,
        loading = transfers.finderLoading,
        listing = transfers.finderListing,
        onDismiss = { viewModel.closeRemoteFinder() },
        onRefresh = { viewModel.refreshRemoteFinder() },
        onNavigateUp = { viewModel.remoteFinderNavigateUp() },
        onOpenPath = { viewModel.openRemoteFinderPath(it) },
        onDownloadFile = { viewModel.downloadRemoteFinderFile(it) },
        onUploadHere = pickFileForFinder,
        folderTransferSupported = remember { canExportReceivedFolder() },
        onDownloadFolder = { viewModel.downloadRemoteFinderFolder(it) },
        onUploadFolder = chooseFolderForFinder,
    )

    LuminaDisplayPickerSheet(
        visible = display.displayPickerVisible,
        displays = display.displays,
        selectedIndex = display.selectedDisplayIndex,
        onDismiss = { viewModel.dismissDisplayPicker() },
        onSelect = { viewModel.selectDisplay(it) },
    )

    SessionChatSheet(
        visible = tools.chatVisible,
        messages = tools.chatMessages,
        onSend = { viewModel.sendChatMessage(it) },
        onDismiss = { viewModel.toggleChat() },
    )

    SessionTunnelSheet(
        visible = tools.tunnelSheetVisible,
        tunnels = tools.tunnels,
        onOpen = { viewModel.openTunnel(it) },
        onClose = { viewModel.closeTunnel(it) },
        onDismiss = { viewModel.toggleTunnelSheet() },
    )
}
