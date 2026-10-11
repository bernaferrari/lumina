package com.lumina.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.domain.model.RemotePointerMode
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

private enum class SessionToolGroup(val title: String) {
    Input("Input"),
    Screen("Screen"),
    Files("Files and sharing"),
    Advanced("Advanced"),
    End(""),
}

private data class SessionOverflowAction(
    val label: String,
    val icon: ImageVector,
    val selected: Boolean = false,
    val onClick: () -> Unit,
    val enabled: Boolean = true,
    val disabledReason: String? = null,
    val group: SessionToolGroup = SessionToolGroup.Advanced,
    val destructive: Boolean = false,
)

/** Where session tools live: a bottom dock on touch devices, the header on desktop. */
enum class SessionToolbarPlacement { Dock, Header }

/** Compact Omarchy session dock; secondary tools share one permission-aware menu. */
@Composable
fun LuminaSessionFloatingToolbar(
    onDisconnect: () -> Unit,
    onCycleDisplay: () -> Unit,
    onToggleViewport: () -> Unit,
    displayCount: Int = 1,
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
    watchOnlyMode: Boolean,
    browserScreenViewOnly: Boolean = false,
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
    placement: SessionToolbarPlacement = SessionToolbarPlacement.Dock,
    modifier: Modifier = Modifier,
) {
    val localizedKeyboard = stringResource(Res.string.ui_keyboard_6662c4)
    val localizedFiles = stringResource(Res.string.ui_files_6ce6c5)
    val localizedMore = stringResource(Res.string.ux_more)

    var overflowOpen by remember { mutableStateOf(false) }

    val icons = com.lumina.ui.components.home.OmarchyHomeIcons
    val overflowActions =
        buildList {
            // Input
            add(
                SessionOverflowAction(
                    if (watchOnlyMode) "Enable control" else "View only",
                    icons.Eye,
                    watchOnlyMode,
                    onToggleWatchOnly,
                    group = SessionToolGroup.Input,
                ),
            )
            // Pointer mode only changes how touch drives the cursor.
            if (com.lumina.ui.platform.prefersOnScreenKeyboard) {
                add(
                    SessionOverflowAction(
                        "Trackpad pointer",
                        icons.Pointer,
                        pointerMode == RemotePointerMode.TRACKPAD,
                        onTogglePointerMode,
                        group = SessionToolGroup.Input,
                    ),
                )
            }
            if (keyboardSupported) {
                add(
                    SessionOverflowAction(
                        "Keyboard",
                        icons.Keyboard,
                        keyboardVisible,
                        onToggleKeyboard ?: {
                        },
                        keyboardEnabled,
                        keyboardDisabledReason,
                        SessionToolGroup.Input,
                    ),
                )
            }
            if (touchBarSupported) {
                add(
                    SessionOverflowAction(
                        "Touch Bar",
                        icons.Command,
                        touchBarVisible,
                        onToggleTouchBar ?: {
                        },
                        touchBarEnabled,
                        touchBarDisabledReason,
                        SessionToolGroup.Input,
                    ),
                )
            }
            add(
                SessionOverflowAction(
                    "Natural scrolling",
                    icons.Scroll,
                    reverseScroll,
                    onToggleReverseScroll,
                    group = SessionToolGroup.Input,
                ),
            )
            // Screen
            // Only offer a display switch when there is another display to switch to.
            if (!browserScreenViewOnly &&
                displayCount >
                1
            ) {
                add(SessionOverflowAction("Switch display", icons.Monitor, onClick = onCycleDisplay, group = SessionToolGroup.Screen))
            }
            add(SessionOverflowAction("Screen size", icons.Phone, viewportBarVisible, onToggleViewport, group = SessionToolGroup.Screen))
            add(
                SessionOverflowAction(
                    "Screenshot",
                    icons.Camera,
                    onClick = onScreenshot,
                    enabled = screenshotEnabled,
                    disabledReason = screenshotDisabledReason,
                    group = SessionToolGroup.Screen,
                ),
            )
            if (!browserScreenViewOnly && recordingSupported && onToggleRecording != null) {
                add(
                    SessionOverflowAction(
                        "Record session",
                        icons.Record,
                        recordingEnabled,
                        onToggleRecording,
                        group = SessionToolGroup.Screen,
                    ),
                )
            }
            if (!browserScreenViewOnly && audioSupported) {
                add(
                    SessionOverflowAction(
                        "Sound",
                        if (audioEnabled) icons.Volume else icons.Mute,
                        audioEnabled,
                        onToggleAudio,
                        group = SessionToolGroup.Screen,
                    ),
                )
            }
            add(SessionOverflowAction("Whiteboard", icons.Edit, annotationMode, onToggleAnnotation, group = SessionToolGroup.Screen))
            // Files and sharing
            add(
                SessionOverflowAction(
                    fileTransferLabel,
                    icons.Upload,
                    onClick = onFileTransfer,
                    enabled = fileTransferEnabled,
                    disabledReason = fileTransferDisabledReason,
                    group = SessionToolGroup.Files,
                ),
            )
            add(
                SessionOverflowAction(
                    "Remote files",
                    icons.Folder,
                    onClick = onRemoteFinder,
                    enabled = remoteFinderEnabled,
                    disabledReason = remoteFinderDisabledReason,
                    group = SessionToolGroup.Files,
                ),
            )
            add(
                SessionOverflowAction(
                    clipboardLabel,
                    icons.Paste,
                    onClick = onClipboard,
                    enabled = clipboardEnabled,
                    disabledReason = clipboardDisabledReason,
                    group = SessionToolGroup.Files,
                ),
            )
            add(SessionOverflowAction("Chat", icons.Chat, chatVisible, onChat, group = SessionToolGroup.Files))
            if (collaborationSupported) {
                add(
                    SessionOverflowAction(
                        "Share control",
                        icons.Users,
                        collaborationEnabled,
                        onToggleCollab,
                        group = SessionToolGroup.Files,
                    ),
                )
            }
            // Advanced
            add(SessionOverflowAction("Switch sides", icons.Swap, onClick = onSwitchSides, group = SessionToolGroup.Advanced))
            if (onTransferSession !=
                null
            ) {
                add(
                    SessionOverflowAction(
                        "Transfer session",
                        icons.Send,
                        onClick = onTransferSession,
                        group = SessionToolGroup.Advanced,
                    ),
                )
            }
            if (developerMode) {
                add(SessionOverflowAction("Tunnels", icons.Key, onClick = onTunnels, group = SessionToolGroup.Advanced))
                add(SessionOverflowAction("VPN tunnel", icons.Lock, vpnActive, onToggleVpn, group = SessionToolGroup.Advanced))
            }
            if (powerActionsSupported) add(SessionOverflowAction("Power", icons.Bolt, onClick = onPower, group = SessionToolGroup.Advanced))
            // End
            add(SessionOverflowAction("Disconnect", icons.Power, onClick = onDisconnect, group = SessionToolGroup.End, destructive = true))
        }.filter { !browserScreenViewOnly || it.group in setOf(SessionToolGroup.Screen, SessionToolGroup.End) }

    if (placement == SessionToolbarPlacement.Header) {
        // Desktop: tools sit in the title bar so the remote screen keeps the whole window.
        Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            if (!browserScreenViewOnly) {
                SessionHeaderTool(
                    clipboardLabel,
                    icons.Paste,
                    onClipboard,
                    enabled = clipboardEnabled,
                    disabledReason = clipboardDisabledReason,
                )
                SessionHeaderTool(
                    fileTransferLabel,
                    icons.Upload,
                    onFileTransfer,
                    enabled = fileTransferEnabled,
                    disabledReason = fileTransferDisabledReason,
                )
            }
            SessionHeaderTool(
                "Screenshot",
                icons.Camera,
                onScreenshot,
                enabled = screenshotEnabled,
                disabledReason = screenshotDisabledReason,
                showLabel = false,
            )
            SessionHeaderTool("More", icons.More, { overflowOpen = true }, selected = overflowOpen)
        }
        if (overflowOpen) SessionToolsPanel(overflowActions, onDismiss = { overflowOpen = false })
        return
    }
    BoxWithConstraints(modifier.widthIn(max = 520.dp).fillMaxWidth()) {
        // Wide docks put icon and label side by side; narrow ones stack them.
        val inline = maxWidth >= 440.dp
        Row(
            modifier = Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(4.dp))
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.94f))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(4.dp)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val divider: @Composable () -> Unit = {
                Box(Modifier.width(1.dp).height(24.dp).background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)))
            }
            if (!browserScreenViewOnly) {
                SessionDockAction(
                    label = pointerMode.label,
                    icon = icons.Pointer,
                    selected = pointerMode == RemotePointerMode.TRACKPAD,
                    onClick = onTogglePointerMode,
                    modifier = Modifier.weight(1f),
                    inline = inline,
                )
                divider()
                if (keyboardSupported) {
                    SessionDockAction(
                        label = localizedKeyboard,
                        icon = icons.Keyboard,
                        selected = keyboardVisible,
                        onClick = onToggleKeyboard ?: {},
                        enabled = keyboardEnabled,
                        disabledReason = keyboardDisabledReason,
                        modifier = Modifier.weight(1f),
                        inline = inline,
                    )
                } else {
                    SessionDockAction(
                        label = localizedFiles,
                        icon = icons.Upload,
                        onClick = onFileTransfer,
                        enabled = fileTransferEnabled,
                        disabledReason = fileTransferDisabledReason,
                        modifier = Modifier.weight(1f),
                        inline = inline,
                    )
                }
                divider()
                SessionDockAction(
                    label = clipboardLabel,
                    icon = icons.Paste,
                    onClick = onClipboard,
                    enabled = clipboardEnabled,
                    disabledReason = clipboardDisabledReason,
                    modifier = Modifier.weight(1f),
                    inline = inline,
                )
                divider()
            }
            SessionDockAction(
                label = localizedMore,
                icon = icons.More,
                selected = overflowOpen,
                onClick = { overflowOpen = true },
                modifier = Modifier.weight(1f),
                inline = inline,
            )
        }
    }
    if (overflowOpen) {
        SessionToolsPanel(overflowActions, onDismiss = { overflowOpen = false })
    }
}

/** "More": every session tool, grouped, in the shared dialog frame. Disconnect sits apart at the end. */
@Composable
private fun SessionToolsPanel(actions: List<SessionOverflowAction>, onDismiss: () -> Unit) {
    val groups = actions.groupBy { it.group }.entries.sortedBy { it.key }.map { it.key to it.value }
    DialogHostConstraints { hostWidth, _ ->
        val twoColumns = hostWidth >= 760.dp
        LuminaConnectionDialog(
            title = stringResource(Res.string.ui_session_f7f199),
            onDismiss = onDismiss,
            maxPanelWidth = if (twoColumns) 720.dp else 440.dp,
        ) {
            if (twoColumns) {
                // Each group goes to the shorter column so the panel fits without scrolling.
                val left = mutableListOf<Pair<SessionToolGroup, List<SessionOverflowAction>>>()
                val right = mutableListOf<Pair<SessionToolGroup, List<SessionOverflowAction>>>()
                var leftRows = 0
                var rightRows = 0
                groups.forEach { entry ->
                    val rows = entry.second.size + 1
                    if (leftRows <= rightRows) {
                        left += entry
                        leftRows += rows
                    } else {
                        right += entry
                        rightRows += rows
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        left.forEach { (g, items) -> SessionToolGroupSection(g, items, onDismiss) }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        right.forEach { (g, items) -> SessionToolGroupSection(g, items, onDismiss) }
                    }
                }
            } else {
                groups.forEach { (g, items) -> SessionToolGroupSection(g, items, onDismiss) }
            }
            if (!com.lumina.ui.platform.prefersOnScreenKeyboard) {
                FormFieldHint(
                    "Ctrl+Alt+Enter toggles full screen. Ctrl+Alt+End sends Ctrl+Alt+Delete. Every other key goes to the remote computer.",
                )
            }
        }
    }
}

@Composable
private fun SessionToolGroupSection(group: SessionToolGroup, items: List<SessionOverflowAction>, onDismiss: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (group.title.isNotEmpty()) {
            LuminaSectionLabel(group.title, Modifier.padding(start = 2.dp))
        }
        LuminaChoiceGroup {
            items.forEachIndexed { index, action ->
                if (index > 0) LuminaChoiceDivider()
                val tint = when {
                    action.destructive -> MaterialTheme.colorScheme.error
                    action.selected -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 44.dp)
                        .clickable(enabled = action.enabled, role = Role.Button) {
                            onDismiss()
                            action.onClick()
                        }
                        .semantics {
                            if (action.selected) stateDescription = "On"
                            if (!action.enabled) action.disabledReason?.let { stateDescription = "Unavailable: $it" }
                        }
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Icon(action.icon, null, Modifier.size(17.dp), tint = if (action.enabled) tint else tint.copy(alpha = 0.4f))
                    Column(Modifier.weight(1f)) {
                        Text(
                            action.label,
                            style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp),
                            color = when {
                                !action.enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                                action.destructive -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.onSurface
                            },
                        )
                        if (!action.enabled && action.disabledReason != null) {
                            Text(
                                action.disabledReason,
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (action.selected) {
                        Text(
                            stringResource(Res.string.ui_on_130011),
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                            color = MaterialTheme.colorScheme.primary,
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
    inline: Boolean = true,
) {
    val tint = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
        selected -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurface
    }
    Box(
        modifier
            .heightIn(min = 52.dp)
            .background(if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.10f) else Color.Transparent)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics {
                if (selected) stateDescription = "On"
                if (!enabled) disabledReason?.let { stateDescription = "Unavailable: $it" }
            },
        contentAlignment = Alignment.Center,
    ) {
        val text: @Composable () -> Unit = {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp, fontWeight = FontWeight.Normal),
                color = tint,
                maxLines = 1,
            )
        }
        if (inline) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(17.dp))
                text()
            }
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(vertical = 8.dp),
            ) {
                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(17.dp))
                text()
            }
        }
    }
}

/** A title-bar tool: icon with a short label, quiet until hovered. */
@Composable
private fun SessionHeaderTool(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    enabled: Boolean = true,
    disabledReason: String? = null,
    selected: Boolean = false,
    showLabel: Boolean = true,
) {
    val tint = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
        selected -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    if (!showLabel) {
        LuminaTooltip(label) { SessionHeaderToolBody(label, icon, onClick, enabled, disabledReason, tint, showLabel = false) }
    } else {
        SessionHeaderToolBody(label, icon, onClick, enabled, disabledReason, tint, showLabel = true)
    }
}

@Composable
private fun SessionHeaderToolBody(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    enabled: Boolean,
    disabledReason: String?,
    tint: androidx.compose.ui.graphics.Color,
    showLabel: Boolean,
) {
    Row(
        Modifier.clip(RoundedCornerShape(3.dp))
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = label, onClick = onClick)
            .semantics {
                if (!showLabel) contentDescription = label
                if (!enabled) disabledReason?.let { stateDescription = "Unavailable: $it" }
            }
            .heightIn(min = 36.dp)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Icon(icon, null, Modifier.size(16.dp), tint = tint)
        if (showLabel) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp, fontWeight = FontWeight.Normal),
                color = tint,
                maxLines = 1,
            )
        }
    }
}
