@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.lumina.ui.components.session

import com.lumina.ui.theme.LuminaIconSize
import com.lumina.ui.theme.LuminaCorners
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.security.PermissionDecision
import com.lumina.domain.security.SessionPermissionPolicy
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.PowerAction
import com.lumina.engine.protocol.TransferDirection
import com.lumina.ui.components.ConnectionFailedIllustration
import com.lumina.ui.components.LuminaSessionFloatingToolbar
import com.lumina.ui.components.LuminaViewportPresetBar
import com.lumina.ui.components.OmarchyAlertDialog
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.components.sessionStatusHint
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.res.*
import com.lumina.ui.text.asString
import com.lumina.ui.theme.LuminaExpressiveMotion
import com.lumina.ui.viewmodel.SessionConnectionState
import com.lumina.ui.viewmodel.SessionInputState
import com.lumina.ui.viewmodel.SessionTransferState
import com.lumina.ui.viewmodel.SessionViewModel
import com.lumina.ui.viewmodel.supportsRemoteFiles
import com.lumina.ui.viewmodel.formatFileTransferProgress
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun sessionControlUnavailableReason(connected: Boolean, decision: PermissionDecision, supported: Boolean = true): String? {
    if (!connected) return stringResource(Res.string.session_session_is_not_connected)
    if (!supported) return stringResource(Res.string.session_file_transfer_is_disabled)
    return (decision as? PermissionDecision.Deny)?.reason
}

/**
 * Session status + toolbar cluster, extracted from
 * [com.lumina.ui.screens.SessionScreen]: the floating header bar, the
 * connection-failed overlay, the bottom control bar (viewport presets, file
 * transfer, floating toolbar).
 */

@Composable
internal fun SessionHeaderBar(
    title: String,
    connectionStatus: ConnectionStatus,
    onBack: () -> Unit,
    onToggleToolbar: () -> Unit,
    toolbarVisible: Boolean,
    companionMode: Boolean = false,
    companionDeckVisible: Boolean = false,
    onToggleCompanionDeck: () -> Unit = {},
    onConnectionDetails: () -> Unit = {},
    awaitingAuthentication: Boolean = false,
    companionAvailable: Boolean = true,
    tools: (@Composable () -> Unit)? = null,
    trailingTools: (@Composable () -> Unit)? = null,
    fullscreen: Boolean = false,
    onToggleFullscreen: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val l10nSignInRequired = stringResource(Res.string.session_sign_in_required)
    val l10nConnectionDetails = stringResource(Res.string.session_connection_details)
    val l10nHideControlDeck = stringResource(Res.string.session_hide_control_deck)
    val l10nShowControlDeck = stringResource(Res.string.session_show_control_deck)
    val l10nExitFullScreenCtrl = stringResource(Res.string.session_exit_full_screen_ctrl_alt_enter)
    val l10nFullScreenCtrlAlt = stringResource(Res.string.session_full_screen_ctrl_alt_enter)
    val colors = MaterialTheme.colorScheme
    val connected = connectionStatus == ConnectionStatus.CONNECTED
    // A slim edge-to-edge bar, like a window title bar: identity on the left, tools on the right.
    Row(
        modifier = modifier.fillMaxWidth()
            .background(colors.surface)
            .drawBehind { drawLine(colors.outlineVariant, Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f), 1f) }
            .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
            .heightIn(min = 52.dp)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        SessionHeaderIcon(com.lumina.ui.components.home.OmarchyHomeIcons.Back, stringResource(Res.string.session_leave_cd), onBack)
        Column(Modifier.weight(1f).padding(start = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!connected || awaitingAuthentication) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(
                        Modifier.size(6.dp).background(
                            if (connectionStatus == ConnectionStatus.ERROR) colors.error else colors.tertiary,
                            CircleShape,
                        ),
                    )
                    Text(
                        text = if (awaitingAuthentication) l10nSignInRequired else sessionStatusHint(connectionStatus),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (connected) tools?.invoke()
        SessionHeaderIcon(if (connected) com.lumina.ui.components.home.OmarchyHomeIcons.Performance else com.lumina.ui.components.home.OmarchyHomeIcons.Info, l10nConnectionDetails, onConnectionDetails)
        if (connected) {
            if (companionAvailable) {
                SessionHeaderIcon(
                    com.lumina.ui.components.home.OmarchyHomeIcons.Grid,
                    if (companionDeckVisible) l10nHideControlDeck else l10nShowControlDeck,
                    onToggleCompanionDeck,
                    selected = companionDeckVisible,
                )
            }
            if (onToggleFullscreen != null) {
                // Desktop: the window can take the whole screen; Ctrl+Alt+Enter does the same from the keyboard.
                SessionHeaderIcon(
                    if (fullscreen) {
                        com.lumina.ui.components.home.OmarchyHomeIcons.FullscreenExit
                    } else {
                        com.lumina.ui.components.home.OmarchyHomeIcons.Fullscreen
                    },
                    if (fullscreen) l10nExitFullScreenCtrl else l10nFullScreenCtrlAlt,
                    onToggleFullscreen,
                )
            } else if (prefersOnScreenKeyboard && trailingTools != null) {
                trailingTools()
            } else {
                val controlsAction = if (toolbarVisible) {
                    stringResource(Res.string.session_hide_controls_cd)
                } else {
                    stringResource(Res.string.session_show_controls_cd)
                }
                TextButton(
                    onClick = onToggleToolbar,
                    modifier = Modifier.heightIn(min = 48.dp).semantics {
                        contentDescription = controlsAction
                        selected = toolbarVisible
                    },
                ) {
                    Icon(
                        com.lumina.ui.components.home.OmarchyHomeIcons.HideControls,
                        contentDescription = null,
                        modifier = Modifier.size(LuminaIconSize.Medium),
                        tint = if (!toolbarVisible) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(Res.string.session_controls_label), maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun SessionHeaderIcon(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    selected: Boolean = false,
) {
    com.lumina.ui.components.LuminaTooltip(label) {
        IconButton(onClick = onClick) {
            Icon(
                icon,
                contentDescription = label,
                modifier = Modifier.size(LuminaIconSize.Medium),
                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun SessionErrorOverlay(
    message: String,
    onRetry: () -> Unit,
    onLeave: () -> Unit,
    modifier: Modifier = Modifier,
    previouslyConnected: Boolean = false,
) {
    Surface(
        modifier =
        modifier
            .padding(24.dp)
            .widthIn(max = 480.dp)
            .fillMaxWidth(),
        shape = LuminaCorners.Pane,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ConnectionFailedIllustration()
            Text(
                text = stringResource(
                    if (previouslyConnected) Res.string.session_connection_interrupted else Res.string.status_error,
                ),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = message,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            Text(
                text = stringResource(Res.string.session_connect_help),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                textAlign = TextAlign.Center,
            )
            // One primary action; leaving is the quiet one, as in every Lumina modal footer.
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                com.lumina.ui.components.OmarchyTextButton(onClick = onLeave, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(Res.string.session_go_back))
                }
                OmarchyButton(onClick = onRetry, modifier = Modifier.heightIn(min = 48.dp)) {
                    Icon(
                        com.lumina.ui.components.home.OmarchyHomeIcons.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(LuminaIconSize.Medium),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(Res.string.ux_try_again))
                }
            }
        }
    }
}

/** The floating session toolbar, with its enter/exit animation. */
@Composable
internal fun SessionFloatingToolbar(
    viewModel: SessionViewModel,
    pickFile: () -> Unit,
    developerMode: Boolean = false,
    placement: com.lumina.ui.components.SessionToolbarPlacement = com.lumina.ui.components.SessionToolbarPlacement.Dock,
    inlineKeyboardState: InlineSessionKeyboardState? = null,
    modifier: Modifier = Modifier,
) {
    val l10nSessionIsNotConnected = stringResource(Res.string.session_session_is_not_connected)
    val l10nAScreenshotIsAlready = stringResource(Res.string.session_a_screenshot_is_already_being_captured)
    val l10nOnScreenKeyboardIs = stringResource(Res.string.session_on_screen_keyboard_is_unavailable_on)
    val l10nTouchBarIsUnavailable = stringResource(Res.string.session_touch_bar_is_unavailable_for_this)
    val connection by viewModel.connectionState.collectAsState()
    val input by viewModel.inputState.collectAsState()
    val display by viewModel.displayState.collectAsState()
    val media by viewModel.mediaState.collectAsState()
    val transfers by viewModel.transferState.collectAsState()
    val tools by viewModel.toolsState.collectAsState()
    val companion by viewModel.companionState.collectAsState()
    val peerCapabilities = companion.companionSnapshot?.takeIf { it.supported }?.capabilities.orEmpty()
    val spatialSpec = LuminaExpressiveMotion.defaultSpatialSpec<IntOffset>()
    val effectsSpec = LuminaExpressiveMotion.defaultEffectsSpec<Float>()
    val connected = connection.connectionStatus == ConnectionStatus.CONNECTED
    val fileTransferReason = sessionControlUnavailableReason(
        connected,
        SessionPermissionPolicy.checkFileTransfer(input.permissions),
        supported = connection.supportsRemoteFiles(transfers),
    )
    val clipboardReason = sessionControlUnavailableReason(
        connected,
        SessionPermissionPolicy.checkClipboard(input.permissions),
    )
    val inputReason = sessionControlUnavailableReason(
        connected,
        SessionPermissionPolicy.checkInput(input.permissions),
    )
    val chatReason = sessionControlUnavailableReason(
        connected,
        SessionPermissionPolicy.checkChat(input.permissions),
    )
    val tunnelReason = sessionControlUnavailableReason(
        connected,
        SessionPermissionPolicy.checkTunnel(input.permissions),
    )
    val remoteFilesSupported = connection.supportsRemoteFiles(transfers)
    val screenshotReason = when {
        !connected -> l10nSessionIsNotConnected
        media.screenshotBusy -> l10nAScreenshotIsAlready
        else -> null
    }
    val keyboardSupported = prefersOnScreenKeyboard
    val keyboardEnabled = keyboardSupported && inputReason == null
    val touchBarEnabled = connection.macVncTarget && inputReason == null
    var powerMenuVisible by remember { mutableStateOf(false) }
    var transferDialogVisible by remember { mutableStateOf(false) }
    var pendingPowerAction by remember { mutableStateOf<PowerAction?>(null) }
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val density = LocalDensity.current
    val imeOpen = WindowInsets.ime.getBottom(density) > 0
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val inlineState = inlineKeyboardState.takeIf {
        placement == com.lumina.ui.components.SessionToolbarPlacement.Dock && prefersOnScreenKeyboard && !connection.browserScreenViewOnly
    }
    val typingModeState = inlineKeyboardState.takeIf {
        placement == com.lumina.ui.components.SessionToolbarPlacement.MobileMore && prefersOnScreenKeyboard && !connection.browserScreenViewOnly
    }
    if (inlineState != null) {
        LaunchedEffect(imeOpen, keyboardEnabled, windowFocused, input.watchOnlyMode, connected) {
            if (!imeOpen || !keyboardEnabled || !windowFocused || input.watchOnlyMode || !connected) {
                inlineState.accessory.selection = inlineState.accessory.selection.copy(modifiers = emptySet())
            }
        }
    }
    val inlineKeyboard: (@Composable (Modifier) -> Unit)? = inlineState?.let { state ->
        { slotModifier: Modifier ->
            InlineSessionTypingInput(
                state = state,
                enabled = keyboardEnabled && !input.watchOnlyMode,
                onInput = { events -> viewModel.sendLiteralInput(inlineKeyboardBatch(events, connection.isVncSession)) },
                onSendDraft = { viewModel.sendInlineDraft(it) },
                modifier = slotModifier.fillMaxWidth(),
            )
        }
    }
    val inlineKeyboardAccessory: (@Composable () -> Unit)? = if (inlineState != null && imeOpen && inlineState.focused) {
        {
            InlineSessionKeyboardAccessory(
                state = inlineState,
                enabled = keyboardEnabled && !input.watchOnlyMode,
                active = true,
                onInput = { events -> viewModel.sendLiteralInput(inlineKeyboardBatch(events, connection.isVncSession)) },
                onHide = {
                    keyboardController?.hide()
                    focusManager.clearFocus()
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    } else {
        null
    }
    AnimatedVisibility(
        visible = connected && (placement == com.lumina.ui.components.SessionToolbarPlacement.MobileMore || display.toolbarVisible),
        enter = slideInVertically(spatialSpec) { it / 2 } + fadeIn(effectsSpec),
        exit = slideOutVertically(spatialSpec) { it / 2 } + fadeOut(effectsSpec),
        modifier = modifier,
    ) {
        LuminaSessionFloatingToolbar(
            onDisconnect = { viewModel.disconnect() },
            onCycleDisplay = { viewModel.cycleDisplay() },
            onToggleViewport = { viewModel.toggleViewportPresetBar() },
            displayCount = display.displays.size,
            displaySelectionAvailable = display.displays.any { it.index == display.selectedDisplayIndex },
            onClipboard = { viewModel.sendFromClipboard() },
            onRemoteFinder = { viewModel.openRemoteFinder() },
            onFileTransfer = pickFile,
            fileTransferEnabled = fileTransferReason == null,
            fileTransferDisabledReason = fileTransferReason,
            showClipboardAction = inlineState?.mode != InlineTypingMode.Draft,
            clipboardEnabled = clipboardReason == null,
            clipboardDisabledReason = clipboardReason,
            clipboardInOverflow = placement != com.lumina.ui.components.SessionToolbarPlacement.MobileMore ||
                !display.toolbarVisible || connection.browserScreenViewOnly,
            remoteFinderEnabled = fileTransferReason == null,
            remoteFinderDisabledReason = fileTransferReason,
            remoteFilesSupported = remoteFilesSupported,
            fileTransferLabel =
            if (prefersOnScreenKeyboard) {
                stringResource(
                    Res.string.sui_send_file,
                )
            } else {
                stringResource(Res.string.sui_send_file)
            },
            // It pastes whatever the clipboard holds, text or a picture: "Paste" in the dock, the
            // title bar, and the menu alike.
            clipboardLabel = stringResource(Res.string.add_paste),
            onToggleCollab = { viewModel.toggleCollaboration() },
            audioSupported = media.audioSupported,
            onToggleAudio = { viewModel.toggleAudio() },
            recordingSupported = media.recordingSupported,
            recordingEnabled = media.recordingEnabled,
            onToggleRecording = { viewModel.toggleRecording() },
            onToggleWatchOnly = { viewModel.toggleWatchOnlyMode() },
            onSelectPointerMode = { viewModel.setPointerMode(it) },
            pointerMode = input.pointerMode,
            collaborationSupported = media.collaborationSupported,
            collaborationEnabled = media.collaborationEnabled,
            audioEnabled = media.audioEnabled,
            watchOnlyMode = input.watchOnlyMode,
            browserScreenViewOnly = connection.browserScreenViewOnly,
            inputDisabledReason = inputReason,
            viewportBarVisible = display.viewportPresetBarVisible,
            keyboardVisible = input.keyboardSheetVisible,
            onToggleKeyboard =
            if (keyboardSupported && keyboardEnabled) {
                { viewModel.toggleKeyboardSheet() }
            } else {
                null
            },
            keyboardSupported = keyboardSupported,
            keyboardEnabled = keyboardEnabled,
            keyboardDisabledReason = inputReason ?: l10nOnScreenKeyboardIs,
            touchBarSupported = connection.macVncTarget,
            touchBarVisible = input.touchBarSheetVisible,
            onToggleTouchBar =
            if (connection.macVncTarget && touchBarEnabled) {
                { viewModel.toggleTouchBarSheet() }
            } else {
                null
            },
            touchBarEnabled = touchBarEnabled,
            touchBarDisabledReason = inputReason ?: l10nTouchBarIsUnavailable,
            onChat = if (connection.supportsLuminaTools) ({ viewModel.toggleChat() }) else null,
            chatVisible = tools.chatVisible,
            chatEnabled = chatReason == null,
            chatDisabledReason = chatReason,
            onScreenshot = { viewModel.takeScreenshot() },
            screenshotEnabled = screenshotReason == null,
            screenshotDisabledReason = screenshotReason,
            onSwitchSides = { viewModel.switchSides() },
            switchSidesSupported = com.lumina.engine.protocol.SWITCH_SIDES_CAPABILITY in peerCapabilities,
            onToggleReverseScroll = { viewModel.toggleReverseScroll() },
            reverseScroll = input.reverseScroll,
            onTunnels = if (connection.supportsLuminaTools) ({ viewModel.toggleTunnelSheet() }) else null,
            tunnelEnabled = tunnelReason == null,
            tunnelDisabledReason = tunnelReason,
            powerActionsSupported =
            !connection.isVncSession &&
                !connection.isRdpSession &&
                !connection.isGliffSession &&
                input.permissions.allowPowerActions,
            onPower = { powerMenuVisible = true },
            onTransferSession = if (com.lumina.engine.protocol.SESSION_TRANSFER_CAPABILITY in peerCapabilities) {
                { transferDialogVisible = true }
            } else {
                null
            },
            developerMode = developerMode,
            placement = placement,
            keyboardInput = inlineKeyboard,
            keyboardAccessory = inlineKeyboardAccessory,
            typingModeChoice = if (placement == com.lumina.ui.components.SessionToolbarPlacement.MobileMore &&
                typingModeState != null && !connection.browserScreenViewOnly
            ) {
                { InlineTypingModeChoice(typingModeState, enabled = keyboardEnabled && !input.watchOnlyMode) }
            } else {
                null
            },
            toolbarVisible = display.toolbarVisible,
            onToggleToolbar = { viewModel.toggleToolbar() },
        )
    }

    if (powerMenuVisible) {
        SessionPowerActionPicker(
            onDismiss = { powerMenuVisible = false },
            onPick = { action ->
                powerMenuVisible = false
                pendingPowerAction = action
            },
        )
    }
    pendingPowerAction?.let { action ->
        SessionPowerActionConfirm(
            action = action,
            onDismiss = { pendingPowerAction = null },
            onConfirm = {
                pendingPowerAction = null
                viewModel.performPowerAction(action)
            },
        )
    }
    if (transferDialogVisible) {
        SessionTransferDialog(
            onDismiss = { transferDialogVisible = false },
            onTransfer = { targetDeviceId, message ->
                transferDialogVisible = false
                viewModel.transferSession(targetDeviceId, message)
            },
        )
    }
}

/**
 * Bottom-aligned control cluster: viewport-preset bar, file-transfer progress,
 * and the floating toolbar. The [Modifier] passed in carries the box alignment
 * + safe-drawing padding from the session screen.
 */
@Composable
internal fun SessionBottomBar(
    viewModel: SessionViewModel,
    pickFile: () -> Unit,
    developerMode: Boolean = false,
    showDock: Boolean = true,
    inlineKeyboardState: InlineSessionKeyboardState? = null,
    modifier: Modifier = Modifier,
) {
    val connection by viewModel.connectionState.collectAsState()
    val display by viewModel.displayState.collectAsState()
    val performance by viewModel.performanceState.collectAsState()
    val qualityPreset by viewModel.qualityPreset.collectAsState()
    val adaptiveLevel by viewModel.adaptiveQualityLevel.collectAsState()
    val qualityBarVisible =
        connection.connectionStatus == ConnectionStatus.CONNECTED && performance.adaptiveQualityActive && display.viewportPresetBarVisible
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        SessionQualityBar(
            preset = qualityPreset,
            level = adaptiveLevel,
            onPresetSelected = viewModel::setQualityPreset,
            visible = qualityBarVisible,
        )

        LuminaViewportPresetBar(
            presets = display.availableViewportPresets,
            selected = display.viewportPreset,
            visible = display.viewportPresetBarVisible,
            onSelect = viewModel::selectViewportPreset,
            onCycle = viewModel::cycleViewportPreset,
        )

        if (showDock) {
            SessionFloatingToolbar(
                viewModel = viewModel,
                pickFile = pickFile,
                developerMode = developerMode,
                inlineKeyboardState = inlineKeyboardState,
            )
        }
    }
}

/** Bounded transfer history; completion comes from the receiver, never from a full meter. */
@Composable
internal fun SessionFileTransfers(
    connection: SessionConnectionState,
    input: SessionInputState,
    transfers: SessionTransferState,
    onCancel: (String) -> Unit,
    onRetryUpload: () -> Unit,
    onRetryDownload: () -> Unit,
    onDismiss: (String) -> Unit,
    onShowReceivedFiles: (() -> Unit)? = null,
    onExportReceivedFile: ((String) -> Unit)? = null,
    folderSaveSupported: Boolean = false,
    onRetrySavingDownloads: (() -> Unit)? = null,
) {
    val l10nOpenRemoteFiles = stringResource(Res.string.session_open_remote_files)
    val l10nChooseAnotherFile = stringResource(Res.string.session_choose_another_file)
    val l10nPreparing = stringResource(Res.string.session_preparing)
    val l10nSaveFolder = stringResource(Res.string.session_save_folder)
    val l10nSaveFile = stringResource(Res.string.session_save_file)
    LazyColumn(Modifier.widthIn(max = 640.dp).fillMaxWidth().heightIn(max = 240.dp)) {
        if (onShowReceivedFiles != null &&
            transfers.fileTransfers.any {
                it.direction == TransferDirection.DOWNLOAD && it.state == FileTransferState.Completed
            }
        ) {
            item(key = -1) {
                OmarchyTextButton(onClick = onShowReceivedFiles, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text(stringResource(Res.string.ui_open_received_folder_f23ca5))
                }
            }
        }
        items(transfers.fileTransfers, key = { it.transferId }) { transfer ->
            val savingFailed = transfer.state == FileTransferState.SavingReceivedFile && transfer.error != null
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        formatFileTransferProgress(transfer).asString(),
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        color = if (transfer.state == FileTransferState.Failed ||
                            transfer.state == FileTransferState.Interrupted ||
                            savingFailed
                        ) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    )
                    if (!transfer.state.isTerminal && transfer.canCancel) {
                        OmarchyTextButton(
                            onClick = { onCancel(transfer.transferId) },
                            modifier = Modifier.heightIn(min = 48.dp),
                            enabled = transfer.state != FileTransferState.Cancelling,
                        ) { Text(stringResource(Res.string.cancel)) }
                    }
                    if (savingFailed && transfer.direction == TransferDirection.DOWNLOAD && onRetrySavingDownloads != null) {
                        // The receiver already owns these bytes. Retrying publication is local,
                        // so it remains available without a connection or remote file permission.
                        OmarchyTextButton(onClick = onRetrySavingDownloads, modifier = Modifier.heightIn(min = 48.dp)) {
                            Text(stringResource(Res.string.file_transfer_retry_saving))
                        }
                    }
                    if ((transfer.state == FileTransferState.Failed || transfer.state == FileTransferState.Interrupted) &&
                        connection.connectionStatus == ConnectionStatus.CONNECTED
                    ) {
                        OmarchyTextButton(
                            onClick = if (transfer.itemKind ==
                                com.lumina.engine.protocol.TransferItemKind.Folder
                            ) {
                                onRetryDownload
                            } else if (transfer.direction ==
                                TransferDirection.UPLOAD
                            ) {
                                onRetryUpload
                            } else {
                                onRetryDownload
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                            enabled = !connection.isGliffSession &&
                                SessionPermissionPolicy.checkFileTransfer(input.permissions) is PermissionDecision.Allow,
                        ) {
                            Text(
                                if (transfer.direction == TransferDirection.UPLOAD &&
                                    transfer.itemKind != com.lumina.engine.protocol.TransferItemKind.Folder
                                ) {
                                    l10nChooseAnotherFile
                                } else {
                                    l10nOpenRemoteFiles
                                },
                            )
                        }
                    }
                    val folder = transfer.itemKind == com.lumina.engine.protocol.TransferItemKind.Folder
                    val token = if (folder) transfer.receivedFolderToken else transfer.receivedFileToken
                    if (onExportReceivedFile != null &&
                        (!folder || folderSaveSupported) &&
                        token != null &&
                        transfer.state == FileTransferState.Completed &&
                        transfer.direction == TransferDirection.DOWNLOAD
                    ) {
                        val preparing = token in transfers.exportingReceivedFileTokens
                        OmarchyTextButton(
                            onClick = { onExportReceivedFile(token) },
                            enabled = !preparing,
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(
                                if (preparing) {
                                    l10nPreparing
                                } else if (folder) {
                                    l10nSaveFolder
                                } else {
                                    l10nSaveFile
                                },
                            )
                        }
                    }
                    if (transfer.state.isTerminal) {
                        IconButton(onClick = { onDismiss(transfer.transferId) }, modifier = Modifier.size(48.dp)) {
                            Icon(
                                com.lumina.ui.components.home.OmarchyHomeIcons.Close,
                                contentDescription = stringResource(Res.string.ui_dismiss_transfer_dd5203),
                            )
                        }
                    }
                }
                if (!transfer.state.isTerminal && !savingFailed) {
                    if (transfer.totalBytes > 0 && transfer.state == FileTransferState.Transferring) {
                        LinearProgressIndicator(
                            progress = { (transfer.bytesTransferred.toDouble() / transfer.totalBytes).toFloat().coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

/** Human-readable label for a [PowerAction], shown in menus and dialogs. */
@Composable
private fun powerActionLabel(action: PowerAction): String = when (action) {
    PowerAction.REBOOT -> stringResource(Res.string.power_reboot)
    PowerAction.SHUTDOWN -> stringResource(Res.string.power_shutdown)
    PowerAction.LOCK -> stringResource(Res.string.power_lock)
    PowerAction.LOGOFF -> stringResource(Res.string.power_logoff)
}

/** First step of the remote-power flow: pick which action to perform. */
@Composable
private fun SessionPowerActionPicker(onDismiss: () -> Unit, onPick: (PowerAction) -> Unit) {
    OmarchyAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.ui_remote_power_ef9ced)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    stringResource(Res.string.ui_the_host_only_runs_these_if_it_allowed_remote_be79ff),
                    style = MaterialTheme.typography.bodySmall,
                )
                PowerAction.entries.forEach { action ->
                    OmarchyTextButton(
                        onClick = { onPick(action) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(powerActionLabel(action))
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { OmarchyTextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) } },
    )
}

/** Second step: confirm the chosen power action before dispatching it to the host. */
@Composable
private fun SessionPowerActionConfirm(action: PowerAction, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    OmarchyAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(Res.string.power_confirm, powerActionLabel(action))) },
        text = {
            Text(
                when (action) {
                    PowerAction.REBOOT -> stringResource(Res.string.power_reboot_description)
                    PowerAction.SHUTDOWN -> stringResource(Res.string.power_shutdown_description)
                    PowerAction.LOCK -> stringResource(Res.string.power_lock_description)
                    PowerAction.LOGOFF -> stringResource(Res.string.power_logoff_description)
                },
            )
        },
        confirmButton = {
            OmarchyTextButton(onClick = onConfirm) {
                Text(powerActionLabel(action))
            }
        },
        dismissButton = { OmarchyTextButton(onClick = onDismiss) { Text(stringResource(Res.string.cancel)) } },
    )
}
