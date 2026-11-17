@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.SessionDiagnosticReport
import com.lumina.domain.model.VncAuthMode
import com.lumina.domain.security.SessionPermissions
import com.lumina.ui.components.LuminaConnectionDialog
import com.lumina.ui.components.LuminaGlassMetricsPanel
import com.lumina.ui.components.LuminaPathChip
import com.lumina.ui.components.LuminaRdpPasswordDialog
import com.lumina.ui.components.LuminaVncPasswordDialog
import com.lumina.ui.components.OmarchyAlertDialog
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyFilledTonalButton
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.components.localizedLabel
import com.lumina.ui.components.sessionStatusHint
import com.lumina.ui.components.whiteboardClearJson
import com.lumina.ui.res.*
import com.lumina.ui.screens.sessionStatusLabel
import com.lumina.ui.text.asString
import com.lumina.ui.text.fill
import com.lumina.ui.viewmodel.PendingPermissionRequest
import com.lumina.ui.viewmodel.SessionViewModel
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/**
 * Session overlay panels + dialogs, extracted from
 * [com.lumina.ui.screens.SessionScreen]: the top status cluster (header,
 * controls hint, mode chips, permission controls, dev metrics), the auth/cert
 * dialogs, and the watch-only mode chip.
 */

/** "Watch only" status chip. */
@Composable
internal fun SessionModeChips(watchOnlyMode: Boolean, modifier: Modifier = Modifier) {
    Row(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (watchOnlyMode) {
            LuminaPathChip(label = stringResource(Res.string.session_watch_only), highlighted = true)
        }
    }
}

/**
 * Compact permission-profile + annotation controls shown on the session screen.
 * Fine-grained toggles are disabled while watch-only is active (the watch-only
 * preset owns input/file/clipboard). Annotations are always allowed.
 */
@Composable
internal fun SessionPermissionControls(
    permissions: SessionPermissions,
    annotationMode: Boolean,
    onToggleAnnotation: () -> Unit,
    onClearAnnotation: () -> Unit,
    onUpdatePermission: ((SessionPermissions) -> SessionPermissions) -> Unit,
) {
    val watchOnly = permissions.watchOnly
    Surface(
        shape = RoundedCornerShape(3.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                OmarchyFilledTonalButton(onClick = onToggleAnnotation) {
                    Text(
                        if (annotationMode) {
                            stringResource(
                                Res.string.session_done_drawing,
                            )
                        } else {
                            stringResource(Res.string.session_annotate)
                        },
                    )
                }
                if (annotationMode) {
                    OmarchyTextButton(onClick = onClearAnnotation) { Text(stringResource(Res.string.clear)) }
                }
                Spacer(modifier = Modifier.weight(1f))
                Text(stringResource(Res.string.session_permissions), style = MaterialTheme.typography.labelLarge)
            }
            Spacer(modifier = Modifier.height(8.dp))
            PermissionSwitchRow(stringResource(Res.string.session_allow_input), permissions.canInput, enabled = !watchOnly) {
                onUpdatePermission { it.copy(canInput = !it.canInput) }
            }
            PermissionSwitchRow(stringResource(Res.string.session_allow_file_transfer), permissions.canFileTransfer, enabled = !watchOnly) {
                onUpdatePermission { it.copy(canFileTransfer = !it.canFileTransfer) }
            }
            PermissionSwitchRow(stringResource(Res.string.session_allow_clipboard), permissions.canClipboard, enabled = !watchOnly) {
                onUpdatePermission { it.copy(canClipboard = !it.canClipboard) }
            }
            PermissionSwitchRow(stringResource(Res.string.session_allow_chat), permissions.canChat, enabled = !watchOnly) {
                onUpdatePermission { it.copy(canChat = !it.canChat) }
            }
        }
    }
}

@Composable
private fun PermissionSwitchRow(label: String, checked: Boolean, enabled: Boolean, onCheckedChange: (Boolean) -> Unit) {
    com.lumina.ui.components.settings.LuminaSwitchRow(label, null, checked, onCheckedChange, enabled = enabled)
}

/** Developer metrics panel (only rendered when developer mode is on). */
@Composable
internal fun SessionDevMetrics(viewModel: SessionViewModel) {
    val l10nQuality = stringResource(Res.string.session_quality)
    val l10nFramesLine = stringResource(Res.string.sui_dev_frames_line)
    val l10nFrameAgeMs = stringResource(Res.string.session_frame_age_ms)
    val l10nWindowSize = stringResource(Res.string.session_window_size)
    val l10nShowing = stringResource(Res.string.session_showing)
    val l10nClipboardSyncing = stringResource(Res.string.session_clipboard_syncing)
    val l10nRemote = stringResource(Res.string.session_remote)
    val l10nInputWatchOnly = stringResource(Res.string.session_input_watch_only)
    val l10nPointer = stringResource(Res.string.session_pointer)
    val connection by viewModel.connectionState.collectAsState()
    val input by viewModel.inputState.collectAsState()
    val display by viewModel.displayState.collectAsState()
    val transfers by viewModel.transferState.collectAsState()
    val performance by viewModel.performanceState.collectAsState()
    LuminaGlassMetricsPanel(
        latencyMs = performance.metrics.latencyMs.roundToInt(),
        fps = performance.metrics.fps.roundToInt(),
        bitrateKbps = performance.metrics.bitrateKbps.roundToInt(),
        statusLabel = sessionStatusLabel(connection.connectionStatus),
        statusActive = connection.connectionStatus == ConnectionStatus.CONNECTED,
        detailLines =
        buildList {
            add(l10nQuality.fill(performance.streamQualityLabel.asString()))
            if (performance.metrics.deliveredFps > 0.0 || performance.metrics.decodedFps > 0.0 || performance.metrics.presentedFps > 0.0) {
                add(
                    l10nFramesLine.fill(
                        performance.metrics.deliveredFps.roundToInt(),
                        performance.metrics.decodedFps.roundToInt(),
                        performance.metrics.presentedFps.roundToInt(),
                    ),
                )
            }
            if (performance.metrics.frameAgeMs > 0.0) {
                add(l10nFrameAgeMs.fill(performance.metrics.frameAgeMs.roundToInt()))
            }
            if (!display.viewportPreset.isFull) {
                add(l10nWindowSize.fill(display.viewportPreset.label))
            }
            display.displays.find { it.index == display.selectedDisplayIndex }?.name?.let {
                add(l10nShowing.fill(it))
            }
            if (transfers.clipboardSyncActive) add(l10nClipboardSyncing)
            transfers.clipboardPreview?.asString()?.let { add(l10nRemote.fill(it.take(40))) }
            transfers.fileTransfers.lastOrNull()?.let { add(com.lumina.ui.viewmodel.formatFileTransferProgress(it).asString()) }
            if (input.watchOnlyMode) {
                add(l10nInputWatchOnly)
            } else {
                add(l10nPointer.fill(input.pointerMode.localizedLabel()))
            }
        },
    )
}

/** VNC / RDP password dialogs and the host-certificate trust prompt. */
@Composable
internal fun SessionAuthDialogs(viewModel: SessionViewModel) {
    val connection by viewModel.connectionState.collectAsState()
    LuminaVncPasswordDialog(
        visible = connection.pendingVncAuth != null,
        displayName = connection.pendingVncAuth?.displayName ?: connection.hostDisplayName,
        authMode = connection.pendingVncAuth?.authMode ?: VncAuthMode.AUTO,
        initialUsername = connection.pendingVncAuth?.username,
        rejected = connection.pendingVncAuth?.rejected == true,
        onDismiss = { viewModel.dismissVncAuth() },
        onSubmit = { password, username -> viewModel.submitVncPassword(password, username) },
    )

    LuminaRdpPasswordDialog(
        visible = connection.pendingRdpAuth != null,
        displayName = connection.pendingRdpAuth?.displayName ?: connection.hostDisplayName,
        initialUsername = connection.pendingRdpAuth?.username,
        initialDomain = connection.pendingRdpAuth?.domain,
        rejected = connection.pendingRdpAuth?.rejected == true,
        onDismiss = { viewModel.dismissRdpAuth() },
        onSubmit = { password, username, domain ->
            viewModel.submitRdpPassword(password, username, domain)
        },
    )

    connection.pendingCertTrust?.let { pending ->
        com.lumina.ui.components.LuminaConnectionDialog(
            title = stringResource(Res.string.session_trust_host),
            onDismiss = { viewModel.rejectCertTrust() },
            maxPanelWidth = 440.dp,
            footer = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OmarchyTextButton(onClick = { viewModel.rejectCertTrust() }) {
                        Text(stringResource(Res.string.cancel))
                    }
                    OmarchyButton(onClick = { viewModel.confirmCertTrust() }) {
                        Text(stringResource(Res.string.session_trust_connect))
                    }
                }
            },
        ) {
            com.lumina.ui.components.LuminaDialogText(stringResource(Res.string.session_trust_body, pending.displayName))
            com.lumina.ui.components.home.MonoBlock(com.lumina.ui.components.home.formatFingerprint(pending.fingerprint))
        }
    }
}

/**
 * Compact session identity with opt-in connection and access panels. The [Modifier] passed in carries the box alignment
 * + safe-drawing + content padding from the session screen.
 */
@Composable
internal fun SessionTopOverlay(
    config: LuminaConfig,
    viewModel: SessionViewModel,
    sessionTitle: String,
    pathLabel: String?,
    diagnosticReport: SessionDiagnosticReport? = null,
    onDiagnosticRetry: (() -> Unit)? = null,
    onDiagnosticReconnect: (() -> Unit)? = null,
    headerTools: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val connection by viewModel.connectionState.collectAsState()
    val input by viewModel.inputState.collectAsState()
    val display by viewModel.displayState.collectAsState()
    val companion by viewModel.companionState.collectAsState()
    var detailsVisible by remember { mutableStateOf(false) }
    var accessVisible by remember { mutableStateOf(false) }
    val windowHost = com.lumina.ui.platform.rememberSessionWindowHost()
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SessionHeaderBar(
            title = sessionTitle,
            pathLabel = pathLabel,
            connectionStatus = connection.connectionStatus,
            onBack = { viewModel.disconnect() },
            onConnectionDetails = { detailsVisible = true },
            awaitingAuthentication =
            connection.pendingVncAuth != null || connection.pendingRdpAuth != null || connection.pendingCertTrust != null,
            companionAvailable = !connection.isVncSession && !connection.isRdpSession && !connection.browserScreenViewOnly,
            onToggleToolbar = { viewModel.toggleToolbar() },
            toolbarVisible = display.toolbarVisible,
            companionMode = connection.companionMode,
            companionDeckVisible = companion.companionDeckVisible,
            onToggleCompanionDeck = { viewModel.toggleCompanionDeck() },
            tools = headerTools,
            fullscreen = windowHost.isFullscreen,
            onToggleFullscreen = if (windowHost.supportsFullscreen) windowHost::toggleFullscreen else null,
        )

        if (input.watchOnlyMode &&
            connection.connectionStatus == ConnectionStatus.CONNECTED
        ) {
            SessionModeChips(
                watchOnlyMode = input.watchOnlyMode,
            )
        }
    }
    if (detailsVisible) {
        LuminaConnectionDialog(title = stringResource(Res.string.ui_connection_6512ee), onDismiss = { detailsVisible = false }) {
            Text(sessionTitle, style = MaterialTheme.typography.titleSmall)
            Text(
                pathLabel ?: sessionStatusHint(connection.connectionStatus),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (connection.connectionStatus == ConnectionStatus.CONNECTED) {
                OmarchyTextButton(onClick = {
                    detailsVisible = false
                    accessVisible = true
                }) { Text(stringResource(Res.string.ui_session_access_bc9424)) }
            }
            diagnosticReport?.let { report ->
                SessionDiagnosticsPanel(
                    report = report,
                    advanced = true,
                    onRetry = onDiagnosticRetry,
                    onReconnect = onDiagnosticReconnect,
                )
            }
            if (config.features.developerMode && connection.connectionStatus == ConnectionStatus.CONNECTED) {
                SessionDevMetrics(viewModel)
            }
        }
    }
    if (accessVisible) {
        LuminaConnectionDialog(title = stringResource(Res.string.ui_session_access_bc9424), onDismiss = { accessVisible = false }) {
            SessionPermissionControls(
                permissions = input.permissions,
                annotationMode = input.annotationMode,
                onToggleAnnotation = {
                    viewModel.toggleAnnotationMode()
                    accessVisible = false
                },
                onClearAnnotation = { viewModel.sendWhiteboard(whiteboardClearJson()) },
                onUpdatePermission = { transform -> viewModel.updatePermission(transform) },
            )
        }
    }
}

/** Friendly label for a permission action key (mirrors Rust action strings). */
@Composable
internal fun permissionActionLabel(action: String): String = when (action) {
    com.lumina.domain.security.PermissionActions.INPUT -> stringResource(Res.string.permission_action_input)
    com.lumina.domain.security.PermissionActions.FILE_TRANSFER -> stringResource(Res.string.permission_action_file)
    com.lumina.domain.security.PermissionActions.CLIPBOARD -> stringResource(Res.string.permission_action_clipboard)
    com.lumina.domain.security.PermissionActions.TUNNEL -> stringResource(Res.string.permission_action_tunnel)
    com.lumina.domain.security.PermissionActions.CHAT -> stringResource(Res.string.permission_action_chat)
    else -> action
}

/**
 * Host-side dialog for an interactive permission request from a viewer. Offers
 * Allow once / Always / Deny, mirroring the `MSG_PERMISSION_RESPONSE` scope.
 */
@Composable
internal fun SessionPermissionDialog(
    pending: PendingPermissionRequest?,
    onAllowOnce: () -> Unit,
    onAllowAlways: () -> Unit,
    onDeny: () -> Unit,
) {
    val request = pending ?: return
    OmarchyAlertDialog(
        onDismissRequest = onDeny,
        title = { Text(stringResource(Res.string.permission_request_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(Res.string.permission_viewer_requests, permissionActionLabel(request.action)))
                if (request.reason.isNotBlank()) {
                    Text(
                        text = stringResource(Res.string.permission_reason, request.reason),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OmarchyTextButton(onClick = onAllowAlways) { Text(stringResource(Res.string.permission_always)) }
                OmarchyButton(onClick = onAllowOnce) { Text(stringResource(Res.string.permission_allow_once)) }
            }
        },
        dismissButton = {
            OmarchyTextButton(onClick = onDeny) { Text(stringResource(Res.string.permission_deny)) }
        },
    )
}

/**
 * Viewer-side banner shown while waiting in the relay connection queue for a
 * busy device. Displays the 1-based queue position.
 */
@Composable
internal fun SessionQueueIndicator(position: Int?, modifier: Modifier = Modifier) {
    val l10nQueuedPosition = stringResource(Res.string.session_queued_position)
    val pos = position ?: return
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(3.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Text(
            l10nQueuedPosition.fill(pos),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            style = MaterialTheme.typography.labelLarge,
        )
    }
}
