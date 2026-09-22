package com.luminaflex.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.KeyboardCommandKey
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material.icons.rounded.Swipe
import androidx.compose.material.icons.rounded.Theaters
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VpnKey
import androidx.compose.material.icons.rounded.VpnLock
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.RemotePointerMode

private data class SessionOverflowAction(
    val label: String,
    val icon: ImageVector,
    val selected: Boolean = false,
    val onClick: () -> Unit,
    val enabled: Boolean = true,
    val disabledReason: String? = null,
)

/** Compact Omarchy session dock; secondary tools share one permission-aware menu. */
@Composable
fun LuminaSessionFloatingToolbar(
    onDisconnect: () -> Unit,
    onToggleCurtain: () -> Unit,
    onCycleDisplay: () -> Unit,
    onToggleViewport: () -> Unit,
    onCycleViewport: () -> Unit,
    onClipboard: () -> Unit,
    onRemoteFinder: () -> Unit,
    onFileTransfer: () -> Unit,
    fileTransferEnabled: Boolean = true,
    fileTransferDisabledReason: String? = null,
    clipboardEnabled: Boolean = true,
    clipboardDisabledReason: String? = null,
    remoteFinderEnabled: Boolean = true,
    remoteFinderDisabledReason: String? = null,
    onToggleCollab: () -> Unit,
    onToggleAudio: () -> Unit,
    recordingSupported: Boolean = false,
    recordingEnabled: Boolean = false,
    onToggleRecording: (() -> Unit)? = null,
    onToggleWatchOnly: () -> Unit,
    onTogglePointerMode: () -> Unit,
    pointerMode: RemotePointerMode,
    collaborationSupported: Boolean,
    collaborationEnabled: Boolean,
    audioSupported: Boolean = false,
    audioEnabled: Boolean,
    curtainSupported: Boolean = true,
    curtainEnabled: Boolean,
    watchOnlyMode: Boolean,
    viewportBarVisible: Boolean,
    keyboardVisible: Boolean = false,
    onToggleKeyboard: (() -> Unit)? = null,
    keyboardSupported: Boolean = onToggleKeyboard != null,
    keyboardEnabled: Boolean = onToggleKeyboard != null,
    keyboardDisabledReason: String? = null,
    touchBarSupported: Boolean = false,
    touchBarVisible: Boolean = false,
    onToggleTouchBar: (() -> Unit)? = null,
    touchBarEnabled: Boolean = onToggleTouchBar != null,
    touchBarDisabledReason: String? = null,
    fileTransferLabel: String = "Send file",
    clipboardLabel: String = "Paste",
    onChat: () -> Unit = {},
    chatVisible: Boolean = false,
    onScreenshot: () -> Unit = {},
    screenshotEnabled: Boolean = true,
    screenshotDisabledReason: String? = null,
    onToggleAnnotation: () -> Unit = {},
    annotationMode: Boolean = false,
    onSwitchSides: () -> Unit = {},
    onToggleReverseScroll: () -> Unit = {},
    reverseScroll: Boolean = false,
    onTunnels: () -> Unit = {},
    powerActionsSupported: Boolean = false,
    onPower: () -> Unit = {},
    onTransferSession: (() -> Unit)? = null,
    onToggleVpn: () -> Unit = {},
    vpnActive: Boolean = false,
    developerMode: Boolean = false,
    modifier: Modifier = Modifier,
) {
    var overflowOpen by remember { mutableStateOf(false) }

    val overflowActions =
        buildList {
            run {
                add(
                    SessionOverflowAction(
                        if (watchOnlyMode) "Enable control" else "View only",
                        Icons.Rounded.Visibility,
                        watchOnlyMode,
                        onToggleWatchOnly,
                    ),
                )
                add(
                    SessionOverflowAction(
                        fileTransferLabel,
                        Icons.Rounded.UploadFile,
                        onClick = onFileTransfer,
                        enabled = fileTransferEnabled,
                        disabledReason = fileTransferDisabledReason,
                    ),
                )
                if (curtainSupported) add(SessionOverflowAction("Privacy curtain", Icons.Rounded.Theaters, curtainEnabled, onToggleCurtain))
                add(SessionOverflowAction("Chat", Icons.AutoMirrored.Rounded.Chat, chatVisible, onChat))
                add(
                    SessionOverflowAction(
                        "Screenshot",
                        Icons.Rounded.PhotoCamera,
                        onClick = onScreenshot,
                        enabled = screenshotEnabled,
                        disabledReason = screenshotDisabledReason,
                    ),
                )
                add(SessionOverflowAction("Disconnect", Icons.Rounded.PowerSettingsNew, onClick = onDisconnect))
            }
            add(
                SessionOverflowAction(
                    label = pointerMode.label,
                    icon =
                    when (pointerMode) {
                        RemotePointerMode.TRACKPAD -> Icons.Rounded.Swipe
                        RemotePointerMode.ABSOLUTE -> Icons.Rounded.TouchApp
                    },
                    selected = pointerMode == RemotePointerMode.TRACKPAD,
                    onClick = onTogglePointerMode,
                ),
            )
            add(
                SessionOverflowAction(
                    label = "Other screen",
                    icon = Icons.Rounded.DesktopWindows,
                    onClick = onCycleDisplay,
                ),
            )
            add(
                SessionOverflowAction(
                    label = "Phone size",
                    icon = Icons.Rounded.Smartphone,
                    selected = viewportBarVisible,
                    onClick = onToggleViewport,
                ),
            )
            add(
                SessionOverflowAction(
                    label = "Swap size",
                    icon = Icons.Rounded.SwapHoriz,
                    onClick = onCycleViewport,
                ),
            )
            add(
                SessionOverflowAction(
                    label = "Remote files",
                    icon = Icons.Rounded.Folder,
                    onClick = onRemoteFinder,
                    enabled = remoteFinderEnabled,
                    disabledReason = remoteFinderDisabledReason,
                ),
            )
            add(
                SessionOverflowAction(
                    label = clipboardLabel,
                    icon = Icons.Rounded.ContentPaste,
                    onClick = onClipboard,
                    enabled = clipboardEnabled,
                    disabledReason = clipboardDisabledReason,
                ),
            )
            if (keyboardSupported) {
                add(
                    SessionOverflowAction(
                        label = "Keyboard",
                        icon = Icons.Rounded.Keyboard,
                        selected = keyboardVisible,
                        onClick = onToggleKeyboard ?: {},
                        enabled = keyboardEnabled,
                        disabledReason = keyboardDisabledReason,
                    ),
                )
            }
            if (touchBarSupported) {
                add(
                    SessionOverflowAction(
                        label = "Touch Bar",
                        icon = Icons.Rounded.KeyboardCommandKey,
                        selected = touchBarVisible,
                        onClick = onToggleTouchBar ?: {},
                        enabled = touchBarEnabled,
                        disabledReason = touchBarDisabledReason,
                    ),
                )
            }
            if (collaborationSupported) {
                add(
                    SessionOverflowAction(
                        label = "Share control",
                        icon = Icons.Rounded.Groups,
                        selected = collaborationEnabled,
                        onClick = onToggleCollab,
                    ),
                )
            }
            if (audioSupported) {
                add(
                    SessionOverflowAction(
                        label = if (audioEnabled) "Mute sound" else "Play sound",
                        icon = if (audioEnabled) Icons.AutoMirrored.Rounded.VolumeUp else Icons.AutoMirrored.Rounded.VolumeOff,
                        selected = audioEnabled,
                        onClick = onToggleAudio,
                    ),
                )
            }
            if (recordingSupported && onToggleRecording != null) {
                add(
                    SessionOverflowAction(
                        label = if (recordingEnabled) "Stop recording" else "Record session",
                        icon = Icons.Rounded.FiberManualRecord,
                        selected = recordingEnabled,
                        onClick = onToggleRecording,
                    ),
                )
            }
            add(SessionOverflowAction("Switch sides", Icons.Rounded.SwapHoriz, onClick = onSwitchSides))
            if (developerMode) {
                add(SessionOverflowAction("Tunnels", Icons.Rounded.VpnKey, onClick = onTunnels))
            }
            if (onTransferSession != null) {
                add(
                    SessionOverflowAction(
                        label = "Transfer session",
                        icon = Icons.AutoMirrored.Rounded.Send,
                        onClick = onTransferSession,
                    ),
                )
            }
            if (developerMode) {
                add(
                    SessionOverflowAction(
                        label = if (vpnActive) "VPN tunnel on" else "VPN tunnel",
                        icon = Icons.Rounded.VpnLock,
                        selected = vpnActive,
                        onClick = onToggleVpn,
                    ),
                )
            }
            add(
                SessionOverflowAction(
                    label = if (reverseScroll) "Natural scroll on" else "Natural scroll",
                    icon = Icons.Rounded.SwapVert,
                    selected = reverseScroll,
                    onClick = onToggleReverseScroll,
                ),
            )
            add(
                SessionOverflowAction(
                    label = if (annotationMode) "Stop drawing" else "Whiteboard",
                    icon = Icons.Rounded.Edit,
                    selected = annotationMode,
                    onClick = onToggleAnnotation,
                ),
            )
            if (powerActionsSupported) {
                add(
                    SessionOverflowAction(
                        label = "Power",
                        icon = Icons.Rounded.Bolt,
                        onClick = onPower,
                    ),
                )
            }
        }

    Surface(
        modifier = modifier.widthIn(max = 440.dp).fillMaxWidth(),
        shape = RoundedCornerShape(4.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            modifier = Modifier.padding(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SessionDockAction(
                label = pointerMode.label,
                icon = if (pointerMode == RemotePointerMode.TRACKPAD) Icons.Rounded.Swipe else Icons.Rounded.TouchApp,
                selected = pointerMode == RemotePointerMode.TRACKPAD,
                onClick = onTogglePointerMode,
                modifier = Modifier.weight(1f),
            )
            if (keyboardSupported) {
                SessionDockAction(
                    label = "Keyboard",
                    icon = Icons.Rounded.Keyboard,
                    selected = keyboardVisible,
                    onClick = onToggleKeyboard ?: {},
                    enabled = keyboardEnabled,
                    disabledReason = keyboardDisabledReason,
                    modifier = Modifier.weight(1f),
                )
            } else {
                SessionDockAction(
                    label = "Files",
                    icon = Icons.Rounded.UploadFile,
                    onClick = onFileTransfer,
                    enabled = fileTransferEnabled,
                    disabledReason = fileTransferDisabledReason,
                    modifier = Modifier.weight(1f),
                )
            }
            SessionDockAction(
                label = clipboardLabel,
                icon = Icons.Rounded.ContentPaste,
                onClick = onClipboard,
                enabled = clipboardEnabled,
                disabledReason = clipboardDisabledReason,
                modifier = Modifier.weight(1f),
            )
            Box(Modifier.weight(1f)) {
                SessionDockAction(
                    label = "More",
                    icon = Icons.Rounded.MoreVert,
                    selected = overflowOpen,
                    onClick = { overflowOpen = true },
                    modifier = Modifier.fillMaxWidth(),
                )
                OmarchyDropdownMenu(
                    expanded = overflowOpen,
                    onDismissRequest = { overflowOpen = false },
                    modifier = Modifier.widthIn(min = 240.dp, max = 320.dp),
                    shape = RoundedCornerShape(4.dp),
                    containerColor = MaterialTheme.colorScheme.surface,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    overflowActions.forEach { action ->
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(
                                        action.label,
                                        color =
                                        if (action.selected) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                    )
                                    if (!action.enabled && action.disabledReason != null) {
                                        Text(
                                            action.disabledReason,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            },
                            leadingIcon = {
                                Icon(
                                    action.icon,
                                    null,
                                    tint =
                                    if (action.selected) {
                                        MaterialTheme.colorScheme.primary
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                )
                            },
                            enabled = action.enabled,
                            modifier = Modifier.semantics {
                                if (action.selected) stateDescription = "On"
                                if (!action.enabled) action.disabledReason?.let { stateDescription = "Unavailable: $it" }
                            },
                            onClick = {
                                overflowOpen = false
                                action.onClick()
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionDockAction(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    enabled: Boolean = true,
    disabledReason: String? = null,
) {
    val tint = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
        selected -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurface
    }
    Surface(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.semantics {
            if (selected) stateDescription = "On"
            if (!enabled) disabledReason?.let { stateDescription = "Unavailable: $it" }
        },
        shape = RoundedCornerShape(2.dp),
        color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.08f) else Color.Transparent,
    ) {
        Column(
            modifier = Modifier.heightIn(min = 56.dp).padding(horizontal = 4.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, color = tint, textAlign = TextAlign.Center)
        }
    }
}
