@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.luminaflex.ui.components.session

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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.ConnectionStatus
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.model.SessionDiagnosticReport
import com.luminaflex.domain.model.VncAuthMode
import com.luminaflex.domain.security.SessionPermissions
import com.luminaflex.ui.components.LuminaConnectionDialog
import com.luminaflex.ui.components.LuminaGlassMetricsPanel
import com.luminaflex.ui.components.LuminaPathChip
import com.luminaflex.ui.components.LuminaRdpPasswordDialog
import com.luminaflex.ui.components.LuminaVncPasswordDialog
import com.luminaflex.ui.components.OmarchyAlertDialog
import com.luminaflex.ui.components.OmarchyButton
import com.luminaflex.ui.components.OmarchyFilledTonalButton
import com.luminaflex.ui.components.OmarchyTextButton
import com.luminaflex.ui.components.sessionStatusHint
import com.luminaflex.ui.components.whiteboardClearJson
import com.luminaflex.ui.res.*
import com.luminaflex.ui.screens.sessionStatusLabel
import com.luminaflex.ui.viewmodel.PendingPermissionRequest
import com.luminaflex.ui.viewmodel.SessionUiState
import com.luminaflex.ui.viewmodel.SessionViewModel
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/**
 * Session overlay panels + dialogs, extracted from
 * [com.luminaflex.ui.screens.SessionScreen]: the top status cluster (header,
 * controls hint, mode chips, permission controls, dev metrics), the auth/cert
 * dialogs, and the watch-only / privacy mode chips.
 */

/** "Watch only" / "Privacy on" status chips. */
@Composable
internal fun SessionModeChips(watchOnlyMode: Boolean, curtainMode: Boolean, modifier: Modifier = Modifier) {
    Row(modifier = modifier, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (watchOnlyMode) {
            LuminaPathChip(label = stringResource(Res.string.session_watch_only), highlighted = true)
        }
        if (curtainMode) {
            LuminaPathChip(label = stringResource(Res.string.session_privacy_on), highlighted = true)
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
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
    }
}

/** Developer metrics panel (only rendered when developer mode is on). */
@Composable
internal fun SessionDevMetrics(state: SessionUiState) {
    LuminaGlassMetricsPanel(
        latencyMs = state.metrics.latencyMs.roundToInt(),
        fps = state.metrics.fps.roundToInt(),
        bitrateKbps = state.metrics.bitrateKbps.roundToInt(),
        statusLabel = sessionStatusLabel(state.connectionStatus),
        statusActive = state.connectionStatus == ConnectionStatus.CONNECTED,
        detailLines =
        buildList {
            add("Quality · ${state.streamQualityLabel}")
            if (state.metrics.deliveredFps > 0.0 || state.metrics.decodedFps > 0.0 || state.metrics.presentedFps > 0.0) {
                add(
                    "Frames · ${state.metrics.deliveredFps.roundToInt()} delivered · " +
                        "${state.metrics.decodedFps.roundToInt()} decoded · " +
                        "${state.metrics.presentedFps.roundToInt()} presented",
                )
            }
            if (state.metrics.frameAgeMs > 0.0) {
                add("Frame age · ${state.metrics.frameAgeMs.roundToInt()} ms")
            }
            if (!state.viewportPreset.isFull) {
                add("Window size · ${state.viewportPreset.label}")
            }
            state.displays.find { it.index == state.selectedDisplayIndex }?.name?.let {
                add("Showing · $it")
            }
            if (state.clipboardSyncActive) add("Clipboard · syncing")
            state.clipboardPreview?.let { add("Remote · ${it.take(40)}") }
            state.fileTransferStatus?.let { add("Sending · $it") }
            if (state.watchOnlyMode) {
                add("Input · watch only")
            } else {
                add("Pointer · ${state.pointerMode.label}")
            }
        },
    )
}

/** VNC / RDP password dialogs and the host-certificate trust prompt. */
@Composable
internal fun SessionAuthDialogs(state: SessionUiState, viewModel: SessionViewModel) {
    LuminaVncPasswordDialog(
        visible = state.pendingVncAuth != null,
        displayName = state.pendingVncAuth?.displayName ?: state.hostDisplayName,
        authMode = state.pendingVncAuth?.authMode ?: VncAuthMode.AUTO,
        initialUsername = state.pendingVncAuth?.username,
        onDismiss = { viewModel.dismissVncAuth() },
        onSubmit = { password, username -> viewModel.submitVncPassword(password, username) },
    )

    LuminaRdpPasswordDialog(
        visible = state.pendingRdpAuth != null,
        displayName = state.pendingRdpAuth?.displayName ?: state.hostDisplayName,
        initialUsername = state.pendingRdpAuth?.username,
        initialDomain = state.pendingRdpAuth?.domain,
        onDismiss = { viewModel.dismissRdpAuth() },
        onSubmit = { password, username, domain ->
            viewModel.submitRdpPassword(password, username, domain)
        },
    )

    state.pendingCertTrust?.let { pending ->
        OmarchyAlertDialog(
            onDismissRequest = { viewModel.rejectCertTrust() },
            title = { Text(stringResource(Res.string.session_trust_host)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(Res.string.session_trust_body, pending.displayName),
                    )
                    Text(
                        text = pending.fingerprint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                OmarchyButton(onClick = { viewModel.confirmCertTrust() }) {
                    Text(stringResource(Res.string.session_trust_connect))
                }
            },
            dismissButton = {
                OmarchyTextButton(onClick = { viewModel.rejectCertTrust() }) {
                    Text(stringResource(Res.string.cancel))
                }
            },
        )
    }
}

/**
 * Compact session identity with opt-in connection and access panels. The [Modifier] passed in carries the box alignment
 * + safe-drawing + content padding from the session screen.
 */
@Composable
internal fun SessionTopOverlay(
    state: SessionUiState,
    config: LuminaConfig,
    viewModel: SessionViewModel,
    sessionTitle: String,
    pathLabel: String?,
    diagnosticReport: SessionDiagnosticReport? = null,
    onDiagnosticRetry: (() -> Unit)? = null,
    onDiagnosticReconnect: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    var detailsVisible by remember { mutableStateOf(false) }
    var accessVisible by remember { mutableStateOf(false) }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SessionHeaderBar(
            title = sessionTitle,
            pathLabel = pathLabel,
            connectionStatus = state.connectionStatus,
            onBack = { viewModel.disconnect() },
            onConnectionDetails = { detailsVisible = true },
            awaitingAuthentication = state.pendingVncAuth != null || state.pendingRdpAuth != null || state.pendingCertTrust != null,
            companionAvailable = !state.isVncSession && !state.isRdpSession,
            onToggleToolbar = { viewModel.toggleToolbar() },
            toolbarVisible = state.toolbarVisible,
            companionMode = state.companionMode,
            companionDeckVisible = state.companionDeckVisible,
            onToggleCompanionDeck = { viewModel.toggleCompanionDeck() },
        )

        if ((state.watchOnlyMode || state.curtainMode) &&
            state.connectionStatus == ConnectionStatus.CONNECTED
        ) {
            SessionModeChips(
                watchOnlyMode = state.watchOnlyMode,
                curtainMode = state.curtainMode,
            )
        }
    }
    if (detailsVisible) {
        LuminaConnectionDialog(title = "Connection", onDismiss = { detailsVisible = false }) {
            Text(sessionTitle, style = MaterialTheme.typography.titleSmall)
            Text(
                pathLabel ?: sessionStatusHint(state.connectionStatus),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (state.connectionStatus == ConnectionStatus.CONNECTED) {
                OmarchyTextButton(onClick = {
                    detailsVisible = false
                    accessVisible = true
                }) { Text("Session access") }
            }
            diagnosticReport?.let { report ->
                SessionDiagnosticsPanel(
                    report = report,
                    advanced = true,
                    onRetry = onDiagnosticRetry,
                    onReconnect = onDiagnosticReconnect,
                )
            }
            if (config.features.developerMode && state.connectionStatus == ConnectionStatus.CONNECTED) {
                SessionDevMetrics(state)
            }
        }
    }
    if (accessVisible) {
        LuminaConnectionDialog(title = "Session access", onDismiss = { accessVisible = false }) {
            SessionPermissionControls(
                permissions = state.permissions,
                annotationMode = state.annotationMode,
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
    com.luminaflex.domain.security.PermissionActions.INPUT -> stringResource(Res.string.permission_action_input)
    com.luminaflex.domain.security.PermissionActions.FILE_TRANSFER -> stringResource(Res.string.permission_action_file)
    com.luminaflex.domain.security.PermissionActions.CLIPBOARD -> stringResource(Res.string.permission_action_clipboard)
    com.luminaflex.domain.security.PermissionActions.TUNNEL -> stringResource(Res.string.permission_action_tunnel)
    com.luminaflex.domain.security.PermissionActions.CHAT -> stringResource(Res.string.permission_action_chat)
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
    val pos = position ?: return
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(3.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
    ) {
        Text(
            "Queued — position $pos",
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

/**
 * Editor for the notes/tags attached to a session-history entry. Used in the
 * session-history detail view to annotate a session after it ends — the relay
 * persists both via `PUT /v1/sessions/{id}/notes`.
 */
@Composable
internal fun SessionHistoryNotesEditor(
    notes: String,
    tags: List<String>,
    onNotesChange: (String) -> Unit,
    onTagsChange: (List<String>) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
            value = notes,
            onValueChange = onNotesChange,
            label = { Text("Notes") },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = tags.joinToString(", "),
            onValueChange = { raw ->
                onTagsChange(raw.split(",").map { it.trim() }.filter { it.isNotEmpty() })
            },
            label = { Text("Tags (comma separated)") },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
