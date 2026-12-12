@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.lumina.ui.components.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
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
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.security.PermissionDecision
import com.lumina.domain.security.SessionPermissionPolicy
import com.lumina.engine.protocol.PowerAction
import com.lumina.ui.components.LuminaSessionFloatingToolbar
import com.lumina.ui.components.LuminaViewportPresetBar
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.res.*
import com.lumina.ui.theme.LuminaExpressiveMotion
import com.lumina.ui.viewmodel.SessionViewModel
import com.lumina.ui.viewmodel.supportsRemoteFiles
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun sessionControlUnavailableReason(connected: Boolean, decision: PermissionDecision, supported: Boolean = true): String? {
    if (!connected) return stringResource(Res.string.session_session_is_not_connected)
    if (!supported) return stringResource(Res.string.session_file_transfer_is_disabled)
    return (decision as? PermissionDecision.Deny)?.reason
}

/**
 * Session floating toolbar and bottom control bar, extracted from
 * [com.lumina.ui.screens.SessionScreen]. Header and error overlays live in
 * `SessionOverlayHeader.kt`; transfer history and power dialogs live in
 * `SessionOverlayTransfersAndPower.kt`.
 */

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
        placement == com.lumina.ui.components.SessionToolbarPlacement.MobileMore &&
            prefersOnScreenKeyboard &&
            !connection.browserScreenViewOnly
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
                !display.toolbarVisible ||
                connection.browserScreenViewOnly,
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
                typingModeState != null &&
                !connection.browserScreenViewOnly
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
