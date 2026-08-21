package com.luminaflex.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.material.icons.rounded.Mouse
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.LoadingIndicatorDefaults
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.RemotePointerMode

/** Morphing Material 3 Expressive loading indicator — use instead of [CircularProgressIndicator]. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LuminaLoadingIndicator(modifier: Modifier = Modifier, size: Dp = 28.dp, color: Color = MaterialTheme.colorScheme.primary) {
    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center,
    ) {
        LoadingIndicator(
            modifier = Modifier.size(size),
            color = color,
            polygons = LoadingIndicatorDefaults.IndeterminateIndicatorPolygons,
        )
    }
}

private data class SessionOverflowAction(val label: String, val icon: ImageVector, val selected: Boolean = false, val onClick: () -> Unit)

/** Material 3 Expressive horizontal floating toolbar for remote session controls. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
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
    touchBarSupported: Boolean = false,
    touchBarVisible: Boolean = false,
    onToggleTouchBar: (() -> Unit)? = null,
    fileTransferLabel: String = "Send file",
    clipboardLabel: String = "Paste",
    onChat: () -> Unit = {},
    chatVisible: Boolean = false,
    onScreenshot: () -> Unit = {},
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
    advancedSurfaces: Boolean = false,
    modifier: Modifier = Modifier,
) {
    var overflowOpen by remember { mutableStateOf(false) }

    val overflowActions =
        buildList {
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
                ),
            )
            add(
                SessionOverflowAction(
                    label = clipboardLabel,
                    icon = Icons.Rounded.ContentPaste,
                    onClick = onClipboard,
                ),
            )
            if (onToggleKeyboard != null) {
                add(
                    SessionOverflowAction(
                        label = "Keyboard",
                        icon = Icons.Rounded.Keyboard,
                        selected = keyboardVisible,
                        onClick = onToggleKeyboard,
                    ),
                )
            }
            if (touchBarSupported && onToggleTouchBar != null) {
                add(
                    SessionOverflowAction(
                        label = "Touch Bar",
                        icon = Icons.Rounded.KeyboardCommandKey,
                        selected = touchBarVisible,
                        onClick = onToggleTouchBar,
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
            if (advancedSurfaces) {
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
            if (advancedSurfaces) {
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

    HorizontalFloatingToolbar(
        expanded = true,
        modifier = modifier,
        colors = FloatingToolbarDefaults.vibrantFloatingToolbarColors(),
        shape = FloatingToolbarDefaults.ContainerShape,
        content = {
            Row(
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LuminaToolbarAction("Disconnect", Icons.Rounded.PowerSettingsNew, false, onDisconnect)
                LuminaToolbarAction(
                    label = if (watchOnlyMode) "Watching" else "Control",
                    icon = if (watchOnlyMode) Icons.Rounded.Visibility else Icons.Rounded.TouchApp,
                    selected = watchOnlyMode,
                    onClick = onToggleWatchOnly,
                )
                LuminaToolbarAction(
                    label = pointerMode.label,
                    icon =
                    when (pointerMode) {
                        RemotePointerMode.TRACKPAD -> Icons.Rounded.Swipe
                        RemotePointerMode.ABSOLUTE -> Icons.Rounded.Mouse
                    },
                    selected = pointerMode == RemotePointerMode.ABSOLUTE,
                    onClick = onTogglePointerMode,
                )
                LuminaToolbarAction(fileTransferLabel, Icons.Rounded.UploadFile, false, onFileTransfer)
                if (curtainSupported) {
                    LuminaToolbarAction("Privacy", Icons.Rounded.Theaters, curtainEnabled, onToggleCurtain)
                }
                if (touchBarSupported && onToggleTouchBar != null) {
                    LuminaToolbarAction(
                        label = "Touch Bar",
                        icon = Icons.Rounded.KeyboardCommandKey,
                        selected = touchBarVisible,
                        onClick = onToggleTouchBar,
                    )
                }
                LuminaToolbarAction(
                    label = if (chatVisible) "Close chat" else "Chat",
                    icon = Icons.AutoMirrored.Rounded.Chat,
                    selected = chatVisible,
                    onClick = onChat,
                )
                LuminaToolbarAction("Capture", Icons.Rounded.PhotoCamera, false, onScreenshot)

                Box {
                    LuminaToolbarAction(
                        label = "More",
                        icon = Icons.Rounded.MoreVert,
                        selected = overflowOpen,
                        onClick = { overflowOpen = true },
                    )
                    DropdownMenu(
                        expanded = overflowOpen,
                        onDismissRequest = { overflowOpen = false },
                    ) {
                        overflowActions.forEach { action ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = action.label,
                                        color =
                                        if (action.selected) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = action.icon,
                                        contentDescription = null,
                                        tint =
                                        if (action.selected) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        },
                                    )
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
        },
    )
}

/** Wavy progress bar for file transfers — Material 3 Expressive determinate indicator. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun LuminaFileTransferProgress(label: String, progress: () -> Float, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LinearWavyProgressIndicator(
            progress = progress,
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.primary,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        )
    }
}
