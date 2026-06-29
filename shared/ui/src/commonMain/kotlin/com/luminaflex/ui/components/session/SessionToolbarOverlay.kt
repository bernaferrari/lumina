@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.luminaflex.ui.components.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.ConnectionStatus
import com.luminaflex.ui.components.ConnectionFailedIllustration
import com.luminaflex.ui.components.LuminaFileTransferProgress
import com.luminaflex.ui.components.LuminaPathChip
import com.luminaflex.ui.components.LuminaSessionFloatingToolbar
import com.luminaflex.ui.components.LuminaViewportPresetBar
import com.luminaflex.ui.components.sessionStatusHint
import com.luminaflex.ui.platform.prefersOnScreenKeyboard
import com.luminaflex.ui.res.*
import com.luminaflex.ui.theme.LuminaExpressiveMotion
import com.luminaflex.ui.viewmodel.SessionUiState
import com.luminaflex.ui.viewmodel.SessionViewModel
import org.jetbrains.compose.resources.stringResource

/**
 * Session status + toolbar cluster, extracted from
 * [com.luminaflex.ui.screens.SessionScreen]: the floating header bar, the
 * connection-failed overlay, the bottom control bar (viewport presets, file
 * transfer, floating toolbar).
 */

@Composable
internal fun SessionHeaderBar(
    title: String,
    pathLabel: String?,
    connectionStatus: ConnectionStatus,
    onBack: () -> Unit,
    onToggleToolbar: () -> Unit,
    toolbarVisible: Boolean,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
        tonalElevation = 3.dp,
        shadowElevation = 4.dp,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = onBack) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = stringResource(Res.string.session_leave_cd),
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = sessionStatusHint(connectionStatus),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            pathLabel?.let { label ->
                LuminaPathChip(
                    label = label,
                    highlighted = true,
                    modifier = Modifier.padding(end = 4.dp),
                )
            }
            IconButton(onClick = onToggleToolbar) {
                Icon(
                    imageVector = if (toolbarVisible) Icons.Rounded.Close else Icons.Rounded.Menu,
                    contentDescription = if (toolbarVisible) stringResource(Res.string.session_hide_controls_cd) else stringResource(Res.string.session_show_controls_cd),
                )
            }
        }
    }
}

@Composable
internal fun SessionErrorOverlay(
    message: String,
    onRetry: () -> Unit,
    onLeave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .padding(24.dp)
            .fillMaxWidth(0.9f),
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 8.dp,
        shadowElevation = 16.dp,
    ) {
        Column(
            modifier = Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ConnectionFailedIllustration()
            Text(
                text = stringResource(Res.string.session_couldnt_connect),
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
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilledTonalButton(onClick = onLeave) {
                    Text(stringResource(Res.string.session_go_back))
                }
                Button(onClick = onRetry) {
                    Icon(Icons.Rounded.Refresh, contentDescription = stringResource(Res.string.session_try_again))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(Res.string.session_try_again))
                }
            }
        }
    }
}

/** The floating session toolbar, with its enter/exit animation. */
@Composable
internal fun SessionFloatingToolbar(
    state: SessionUiState,
    viewModel: SessionViewModel,
    pickFile: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val spatialSpec = LuminaExpressiveMotion.defaultSpatialSpec<IntOffset>()
    val effectsSpec = LuminaExpressiveMotion.defaultEffectsSpec<Float>()
    AnimatedVisibility(
        visible = state.toolbarVisible,
        enter = slideInVertically(spatialSpec) { it / 2 } + fadeIn(effectsSpec),
        exit = slideOutVertically(spatialSpec) { it / 2 } + fadeOut(effectsSpec),
        modifier = modifier,
    ) {
        LuminaSessionFloatingToolbar(
            onDisconnect = { viewModel.disconnect() },
            onToggleCurtain = { viewModel.toggleCurtainMode() },
            curtainSupported = (!state.isVncSession && !state.isRdpSession) ||
                (state.isVncSession && state.vncSftpAvailable),
            onCycleDisplay = { viewModel.cycleDisplay() },
            onToggleViewport = { viewModel.toggleViewportPresetBar() },
            onCycleViewport = { viewModel.cycleViewportPreset() },
            onClipboard = { viewModel.sendFromClipboard() },
            onRemoteFinder = { viewModel.openRemoteFinder() },
            onFileTransfer = pickFile,
            fileTransferLabel = if (prefersOnScreenKeyboard) stringResource(Res.string.session_send_photo) else stringResource(Res.string.session_send_file),
            clipboardLabel = if (prefersOnScreenKeyboard) stringResource(Res.string.session_paste_photo) else stringResource(Res.string.session_paste_now),
            onToggleCollab = { viewModel.toggleCollaboration() },
            audioSupported = state.audioSupported,
            onToggleAudio = { viewModel.toggleAudio() },
            recordingSupported = state.recordingSupported,
            recordingEnabled = state.recordingEnabled,
            onToggleRecording = { viewModel.toggleRecording() },
            onToggleWatchOnly = { viewModel.toggleWatchOnlyMode() },
            onTogglePointerMode = { viewModel.togglePointerMode() },
            pointerMode = state.pointerMode,
            collaborationSupported = state.collaborationSupported,
            collaborationEnabled = state.collaborationEnabled,
            audioEnabled = state.audioEnabled,
            curtainEnabled = state.curtainMode,
            watchOnlyMode = state.watchOnlyMode,
            viewportBarVisible = state.viewportPresetBarVisible,
            keyboardVisible = state.keyboardSheetVisible,
            onToggleKeyboard = if (prefersOnScreenKeyboard && !state.watchOnlyMode) {
                { viewModel.toggleKeyboardSheet() }
            } else {
                null
            },
            touchBarSupported = state.macVncTarget && !state.watchOnlyMode,
            touchBarVisible = state.touchBarSheetVisible,
            onToggleTouchBar = if (state.macVncTarget && !state.watchOnlyMode) {
                { viewModel.toggleTouchBarSheet() }
            } else {
                null
            },
            onChat = { viewModel.toggleChat() },
            chatVisible = state.chatVisible,
            onScreenshot = { viewModel.takeScreenshot() },
            onToggleAnnotation = { viewModel.toggleAnnotationMode() },
            annotationMode = state.annotationMode,
            onSwitchSides = { viewModel.switchSides() },
            onToggleReverseScroll = { viewModel.toggleReverseScroll() },
            reverseScroll = state.reverseScroll,
            onTunnels = { viewModel.toggleTunnelSheet() },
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
    state: SessionUiState,
    viewModel: SessionViewModel,
    pickFile: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val qualityPreset by viewModel.qualityPreset.collectAsState()
    val adaptiveLevel by viewModel.adaptiveQualityLevel.collectAsState()
    val qualityBarVisible =
        state.connectionStatus == ConnectionStatus.CONNECTED && state.adaptiveQualityActive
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
            presets = state.availableViewportPresets,
            selected = state.viewportPreset,
            visible = state.viewportPresetBarVisible,
            onSelect = viewModel::selectViewportPreset,
            onCycle = viewModel::cycleViewportPreset,
        )

        state.fileTransferProgress?.let { transfer ->
            val fraction = if (transfer.totalBytes > 0) {
                transfer.bytesTransferred.toFloat() / transfer.totalBytes.toFloat()
            } else {
                0f
            }
            LuminaFileTransferProgress(
                label = state.fileTransferStatus ?: stringResource(Res.string.session_sending_file),
                progress = { fraction.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(0.92f),
            )
        }

        SessionFloatingToolbar(state = state, viewModel = viewModel, pickFile = pickFile)
    }
}
