package com.lumina.ui.components

import com.lumina.ui.theme.LuminaIconSize
import com.lumina.ui.theme.LuminaCorners
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.domain.model.RemotePointerMode
import com.lumina.ui.components.settings.ConnectedChoiceRow
import com.lumina.ui.res.*
import com.lumina.ui.text.fill
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

internal enum class SessionToolGroup(val title: StringResource?) {
    Input(Res.string.sui_tool_group_input),
    Screen(Res.string.sui_tool_group_screen),
    Files(Res.string.sui_tool_group_files),
    Advanced(Res.string.sui_tool_group_advanced),
    End(null),
}

/** The pointer mode's name in the person's language (the domain enum carries only English). */
@Composable
internal fun RemotePointerMode.localizedLabel(): String = stringResource(
    when (this) {
        RemotePointerMode.TRACKPAD -> Res.string.session_trackpad
        RemotePointerMode.ABSOLUTE -> Res.string.sui_pointer_tap_to_click
    },
)

/** Companion/deck pointer vocabulary uses the same names as the session input settings. */
@Composable
internal fun com.lumina.ui.components.session.SunshinePointerMode.localizedLabel(): String = when (this) {
    com.lumina.ui.components.session.SunshinePointerMode.Touch -> RemotePointerMode.ABSOLUTE.localizedLabel()
    com.lumina.ui.components.session.SunshinePointerMode.Trackpad -> RemotePointerMode.TRACKPAD.localizedLabel()
}

internal data class SessionOverflowAction(
    val label: String,
    val icon: ImageVector,
    val selected: Boolean = false,
    val onClick: () -> Unit,
    val enabled: Boolean = true,
    val disabledReason: String? = null,
    val group: SessionToolGroup = SessionToolGroup.Advanced,
    val destructive: Boolean = false,
    val isSwitch: Boolean = false,
)

/** Where session tools live: a bottom dock on touch devices, the header on desktop. */
enum class SessionToolbarPlacement { Dock, Header, MobileMore }

/** Compact Omarchy session dock; secondary tools share one permission-aware menu. */
@Composable
fun LuminaSessionFloatingToolbar(
    onDisconnect: () -> Unit,
    onCycleDisplay: () -> Unit,
    onToggleViewport: () -> Unit,
    displayCount: Int = 1,
    displaySelectionAvailable: Boolean = true,
    onClipboard: () -> Unit,
    onRemoteFinder: () -> Unit,
    onFileTransfer: () -> Unit,
    fileTransferEnabled: Boolean = true,
    fileTransferDisabledReason: String? = null,
    clipboardEnabled: Boolean = true,
    clipboardDisabledReason: String? = null,
    clipboardInOverflow: Boolean = true,
    showClipboardAction: Boolean = true,
    remoteFinderEnabled: Boolean = true,
    remoteFinderDisabledReason: String? = null,
    remoteFilesSupported: Boolean = true,
    onToggleCollab: () -> Unit,
    onToggleAudio: () -> Unit,
    recordingSupported: Boolean = false,
    recordingEnabled: Boolean = false,
    onToggleRecording: (() -> Unit)? = null,
    onToggleWatchOnly: () -> Unit,
    onSelectPointerMode: ((RemotePointerMode) -> Unit)? = null,
    pointerMode: RemotePointerMode,
    collaborationSupported: Boolean,
    collaborationEnabled: Boolean,
    audioSupported: Boolean = false,
    audioEnabled: Boolean,
    watchOnlyMode: Boolean,
    browserScreenViewOnly: Boolean = false,
    inputDisabledReason: String? = null,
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
    fileTransferLabel: String = stringResource(Res.string.sui_send_file),
    clipboardLabel: String = stringResource(Res.string.add_paste),
    onChat: (() -> Unit)? = null,
    chatVisible: Boolean = false,
    chatEnabled: Boolean = true,
    chatDisabledReason: String? = null,
    onScreenshot: () -> Unit = {},
    screenshotEnabled: Boolean = true,
    screenshotDisabledReason: String? = null,
    onSwitchSides: () -> Unit = {},
    switchSidesSupported: Boolean = false,
    onToggleReverseScroll: () -> Unit = {},
    reverseScroll: Boolean = false,
    onTunnels: (() -> Unit)? = null,
    tunnelEnabled: Boolean = true,
    tunnelDisabledReason: String? = null,
    powerActionsSupported: Boolean = false,
    onPower: () -> Unit = {},
    onTransferSession: (() -> Unit)? = null,
    developerMode: Boolean = false,
    placement: SessionToolbarPlacement = SessionToolbarPlacement.Dock,
    keyboardInput: (@Composable (Modifier) -> Unit)? = null,
    keyboardAccessory: (@Composable () -> Unit)? = null,
    typingModeChoice: (@Composable () -> Unit)? = null,
    toolbarVisible: Boolean = true,
    onToggleToolbar: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val l10nViewOnly = stringResource(Res.string.common_view_only)
    val l10nKeyboard = stringResource(Res.string.common_keyboard)
    val l10nTouchBar = stringResource(Res.string.common_touch_bar)
    val l10nNaturalScrolling = stringResource(Res.string.common_natural_scrolling)
    val l10nSwitchDisplay = stringResource(Res.string.common_switch_display)
    val l10nShowScreenSizes = stringResource(Res.string.sui_show_screen_sizes)
    val l10nSaveScreenshot = stringResource(Res.string.ui_save_screenshot_e56ce5)
    val l10nStartRecording = stringResource(Res.string.sui_start_recording)
    val l10nStopRecording = stringResource(Res.string.sui_stop_recording)
    val l10nSound = stringResource(Res.string.common_sound)
    val l10nRemoteFiles = stringResource(Res.string.common_remote_files)
    val l10nChat = stringResource(Res.string.common_chat)
    val l10nCollaborationCursors = stringResource(Res.string.settings_collab)
    val l10nSwitchSides = stringResource(Res.string.common_switch_sides)
    val l10nTransferSession = stringResource(Res.string.common_transfer_session)
    val l10nTunnels = stringResource(Res.string.common_tunnels)
    val l10nPower = stringResource(Res.string.common_power)
    val l10nDisconnect = stringResource(Res.string.common_disconnect)
    val l10nMore = stringResource(Res.string.common_more)
    val localizedKeyboard = stringResource(Res.string.common_keyboard)
    val localizedFiles = stringResource(Res.string.ui_files_6ce6c5)
    val localizedMore = stringResource(Res.string.common_more)
    val localizedShowControls = stringResource(Res.string.session_show_controls_cd)

    var overflowOpen by remember { mutableStateOf(false) }

    val icons = com.lumina.ui.components.home.OmarchyHomeIcons
    val showPointerMode = com.lumina.ui.platform.prefersOnScreenKeyboard && !browserScreenViewOnly && onSelectPointerMode != null
    val pointerChoicesEnabled = inputDisabledReason == null && !watchOnlyMode

    val overflowActions =
        buildList {
            // Input
            add(
                SessionOverflowAction(
                    l10nViewOnly,
                    icons.Eye,
                    watchOnlyMode,
                    onToggleWatchOnly,
                    group = SessionToolGroup.Input,
                    isSwitch = true,
                ),
            )
            if (keyboardSupported && keyboardInput == null && placement != SessionToolbarPlacement.MobileMore) {
                add(
                    SessionOverflowAction(
                        l10nKeyboard,
                        icons.Keyboard,
                        false,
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
                        l10nTouchBar,
                        icons.Command,
                        false,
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
                    l10nNaturalScrolling,
                    icons.Scroll,
                    reverseScroll,
                    onToggleReverseScroll,
                    enabled = inputDisabledReason == null && !watchOnlyMode,
                    disabledReason = inputDisabledReason,
                    group = SessionToolGroup.Input,
                    isSwitch = true,
                ),
            )
            if (placement == SessionToolbarPlacement.MobileMore && onToggleToolbar != null) {
                add(
                    SessionOverflowAction(
                        localizedShowControls,
                        icons.HideControls,
                        toolbarVisible,
                        onToggleToolbar,
                        group = SessionToolGroup.Screen,
                        isSwitch = true,
                    ),
                )
            }
            // Screen
            // A disconnected output needs an explicit replacement even when only one remains.
            if (!browserScreenViewOnly &&
                (displayCount > 1 || displayCount > 0 && !displaySelectionAvailable)
            ) {
                add(SessionOverflowAction(l10nSwitchDisplay, icons.Monitor, onClick = onCycleDisplay, group = SessionToolGroup.Screen))
            }
            add(SessionOverflowAction(l10nShowScreenSizes, icons.Phone, viewportBarVisible, onToggleViewport, group = SessionToolGroup.Screen, isSwitch = true))
            add(
                SessionOverflowAction(
                    l10nSaveScreenshot,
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
                        if (recordingEnabled) l10nStopRecording else l10nStartRecording,
                        icons.Record,
                        false,
                        onToggleRecording,
                        group = SessionToolGroup.Screen,
                    ),
                )
            }
            if (!browserScreenViewOnly && audioSupported) {
                add(
                    SessionOverflowAction(
                        l10nSound,
                        if (audioEnabled) icons.Volume else icons.Mute,
                        audioEnabled,
                        onToggleAudio,
                        group = SessionToolGroup.Screen,
                        isSwitch = true,
                    ),
                )
            }
            // Files and sharing
            if (remoteFilesSupported) {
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
                        l10nRemoteFiles,
                        icons.Folder,
                        onClick = onRemoteFinder,
                        enabled = remoteFinderEnabled,
                        disabledReason = remoteFinderDisabledReason,
                        group = SessionToolGroup.Files,
                    ),
                )
            }
            if (clipboardInOverflow) {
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
            }
            if (onChat != null) {
                add(
                    SessionOverflowAction(
                        l10nChat,
                        icons.Chat,
                        false,
                        onChat,
                        chatEnabled,
                        chatDisabledReason,
                        SessionToolGroup.Files,
                    ),
                )
            }
            if (collaborationSupported) {
                add(
                    SessionOverflowAction(
                        l10nCollaborationCursors,
                        icons.Users,
                        collaborationEnabled,
                        onToggleCollab,
                        enabled = inputDisabledReason == null && !watchOnlyMode,
                        disabledReason = inputDisabledReason,
                        group = SessionToolGroup.Files,
                        isSwitch = true,
                    ),
                )
            }
            // Advanced
            if (switchSidesSupported) {
                add(SessionOverflowAction(l10nSwitchSides, icons.Swap, onClick = onSwitchSides, group = SessionToolGroup.Advanced))
            }
            if (onTransferSession !=
                null
            ) {
                add(
                    SessionOverflowAction(
                        l10nTransferSession,
                        icons.Send,
                        onClick = onTransferSession,
                        group = SessionToolGroup.Advanced,
                    ),
                )
            }
            if (developerMode && onTunnels != null) {
                add(
                    SessionOverflowAction(
                        l10nTunnels,
                        icons.Key,
                        onClick = onTunnels,
                        enabled = tunnelEnabled,
                        disabledReason = tunnelDisabledReason,
                        group = SessionToolGroup.Advanced,
                    ),
                )
            }
            if (powerActionsSupported) {
                add(
                    SessionOverflowAction(l10nPower, icons.Bolt, onClick = onPower, group = SessionToolGroup.Advanced),
                )
            }
            // End
            add(
                SessionOverflowAction(
                    l10nDisconnect,
                    icons.Power,
                    onClick = onDisconnect,
                    group = SessionToolGroup.End,
                    destructive = true,
                ),
            )
        }.filter { !browserScreenViewOnly || it.group in setOf(SessionToolGroup.Screen, SessionToolGroup.End) }

    @Composable
    fun OverflowPanel() {
        SessionToolsPanel(
            overflowActions,
            onDismiss = { overflowOpen = false },
            pointerMode = pointerMode,
            onSelectPointerMode = onSelectPointerMode,
            showPointerMode = showPointerMode,
            pointerEnabled = pointerChoicesEnabled,
            typingModeChoice = typingModeChoice,
        )
    }

    if (placement == SessionToolbarPlacement.MobileMore) {
        Row(modifier, verticalAlignment = Alignment.CenterVertically) {
            SessionHeaderTool(l10nMore, icons.More, { overflowOpen = true }, selected = overflowOpen, showLabel = false)
        }
        if (overflowOpen) OverflowPanel()
        return
    }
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
                if (remoteFilesSupported) {
                    SessionHeaderTool(
                        fileTransferLabel,
                        icons.Upload,
                        onFileTransfer,
                        enabled = fileTransferEnabled,
                        disabledReason = fileTransferDisabledReason,
                    )
                }
            }
            SessionHeaderTool(
                l10nSaveScreenshot,
                icons.Camera,
                onScreenshot,
                enabled = screenshotEnabled,
                disabledReason = screenshotDisabledReason,
                showLabel = false,
            )
            SessionHeaderTool(l10nMore, icons.More, { overflowOpen = true }, selected = overflowOpen)
        }
        if (overflowOpen) OverflowPanel()
        return
    }
    val inlineTyping = keyboardInput != null
    val dockSeparator = MaterialTheme.colorScheme.outlineVariant
    BoxWithConstraints((if (inlineTyping) modifier.fillMaxWidth() else modifier.widthIn(max = 520.dp).fillMaxWidth())) {
        val inline = maxWidth >= 440.dp
        val dockFrame = if (inlineTyping) {
            Modifier.fillMaxWidth().drawBehind {
                drawLine(
                    dockSeparator,
                    androidx.compose.ui.geometry.Offset(0f, 0.5f),
                    androidx.compose.ui.geometry.Offset(size.width, 0.5f),
                    1f,
                )
            }
        } else {
            Modifier.fillMaxWidth()
                .clip(LuminaCorners.Pane)
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.94f))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, LuminaCorners.Pane)
        }
        Column(modifier = dockFrame) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!browserScreenViewOnly) {
                    if (keyboardInput != null) {
                        keyboardInput(Modifier.weight(1f).padding(start = 6.dp, top = 2.dp, bottom = 2.dp))
                    } else {
                        SessionDockAction(
                            label = if (keyboardSupported) localizedKeyboard else localizedFiles,
                            icon = if (keyboardSupported) icons.Keyboard else icons.Upload,
                            selected = keyboardSupported && keyboardVisible,
                            onClick = if (keyboardSupported) onToggleKeyboard ?: {} else onFileTransfer,
                            enabled = if (keyboardSupported) keyboardEnabled else fileTransferEnabled,
                            disabledReason = if (keyboardSupported) keyboardDisabledReason else fileTransferDisabledReason,
                            modifier = Modifier.weight(1f),
                            inline = inline,
                        )
                        Box(Modifier.width(1.dp).height(24.dp).background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)))
                    }
                    if (showClipboardAction) SessionDockAction(
                        label = clipboardLabel,
                        icon = icons.Paste,
                        onClick = onClipboard,
                        enabled = clipboardEnabled,
                        disabledReason = clipboardDisabledReason,
                        modifier = Modifier.width(48.dp),
                        inline = false,
                        iconOnly = true,
                    )
                }
                if (!inlineTyping) {
                    SessionDockAction(
                        label = localizedMore,
                        icon = icons.More,
                        selected = overflowOpen,
                        onClick = { overflowOpen = true },
                        modifier = if (browserScreenViewOnly) Modifier.weight(1f) else Modifier.width(48.dp),
                        inline = inline && browserScreenViewOnly,
                        iconOnly = !browserScreenViewOnly,
                    )
                }
            }
            keyboardAccessory?.invoke()
        }
    }
    if (overflowOpen) {
        OverflowPanel()
    }
}

/** "More": every session tool, grouped, in the shared dialog frame. Disconnect sits apart at the end. */
@Composable
private fun SessionToolsPanel(
    actions: List<SessionOverflowAction>,
    onDismiss: () -> Unit,
    pointerMode: RemotePointerMode? = null,
    onSelectPointerMode: ((RemotePointerMode) -> Unit)? = null,
    showPointerMode: Boolean = false,
    pointerEnabled: Boolean = true,
    typingModeChoice: (@Composable () -> Unit)? = null,
) {
    val l10nCtrlAltEnterToggles = stringResource(Res.string.common_ctrl_alt_enter_toggles_full_screen)
    val groups = actions.groupBy { it.group }.entries.sortedBy { it.key }.map { it.key to it.value }
    val bodyGroups = groups.filter { it.first != SessionToolGroup.End }
    val endGroups = groups.filter { it.first == SessionToolGroup.End }
    DialogHostConstraints { hostWidth, _ ->
        val hasRightGroups = bodyGroups.any { it.first == SessionToolGroup.Files || it.first == SessionToolGroup.Advanced }
        val twoColumns = hostWidth >= 760.dp && hasRightGroups
        LuminaConnectionDialog(
            title = stringResource(Res.string.ui_session_f7f199),
            onDismiss = onDismiss,
            maxPanelWidth = if (twoColumns) 720.dp else 440.dp,
        ) {
            val pointerSection: @Composable () -> Unit = {
                if (showPointerMode && pointerMode != null && onSelectPointerMode != null) {
                    SessionPointerModeSection(pointerMode, pointerEnabled, onSelectPointerMode)
                }
            }
            val inputWithChoices: @Composable (Pair<SessionToolGroup, List<SessionOverflowAction>>) -> Unit = { entry ->
                SessionToolGroupSection(entry.first, entry.second, onDismiss, leadingContent = typingModeChoice)
            }
            if (twoColumns) {
                val left = bodyGroups.filter { it.first == SessionToolGroup.Input || it.first == SessionToolGroup.Screen }
                val right = bodyGroups.filter { it.first == SessionToolGroup.Files || it.first == SessionToolGroup.Advanced }
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        pointerSection()
                        left.forEach { entry ->
                            if (entry.first == SessionToolGroup.Input) inputWithChoices(entry) else SessionToolGroupSection(entry.first, entry.second, onDismiss)
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        right.forEach { SessionToolGroupSection(it.first, it.second, onDismiss) }
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    pointerSection()
                    bodyGroups.forEach { entry ->
                        if (entry.first == SessionToolGroup.Input) inputWithChoices(entry) else SessionToolGroupSection(entry.first, entry.second, onDismiss)
                    }
                }
            }
            endGroups.forEach { (group, items) -> SessionToolGroupSection(group, items, onDismiss) }
            if (!com.lumina.ui.platform.prefersOnScreenKeyboard) {
                FormFieldHint(l10nCtrlAltEnterToggles)
            }
        }
    }
}

@Composable
internal fun SessionPointerModeSection(
    selected: RemotePointerMode,
    enabled: Boolean,
    onSelected: (RemotePointerMode) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        LuminaSectionLabel(
            stringResource(Res.string.sui_pointer_mode),
            Modifier.padding(start = 2.dp).semantics { heading() },
        )
        ConnectedChoiceRow(
            options = listOf(RemotePointerMode.ABSOLUTE, RemotePointerMode.TRACKPAD).map { it to it.localizedLabel() },
            selected = selected,
            enabled = enabled,
            onSelected = { if (it != selected) onSelected(it) },
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun SessionToolGroupSection(
    group: SessionToolGroup,
    items: List<SessionOverflowAction>,
    onDismiss: () -> Unit,
    leadingContent: (@Composable () -> Unit)? = null,
) {
    val l10nOn = stringResource(Res.string.common_on)
    val l10nUnavailable = stringResource(Res.string.common_unavailable)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        group.title?.let { title ->
            LuminaSectionLabel(stringResource(title), Modifier.padding(start = 2.dp).semantics { heading() })
        }
        leadingContent?.invoke()
        LuminaChoiceGroup {
            items.forEachIndexed { index, action ->
                if (index > 0) LuminaChoiceDivider()
                val tint = when {
                    action.destructive -> MaterialTheme.colorScheme.error
                    action.selected -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .then(
                            if (action.isSwitch) {
                                Modifier.toggleable(
                                    value = action.selected,
                                    enabled = action.enabled,
                                    role = Role.Switch,
                                    onValueChange = { action.onClick() },
                                )
                            } else {
                                Modifier.clickable(enabled = action.enabled, role = Role.Button) {
                                    onDismiss()
                                    action.onClick()
                                }
                            },
                        )
                        .semantics {
                            if (action.selected && !action.isSwitch) stateDescription = l10nOn
                            if (!action.enabled) action.disabledReason?.let { stateDescription = l10nUnavailable.fill(it) }
                        }
                        .padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Icon(action.icon, null, Modifier.size(LuminaIconSize.Medium), tint = if (action.enabled) tint else tint.copy(alpha = 0.4f))
                    Column(Modifier.weight(1f)) {
                        Text(
                            action.label,
                            style = MaterialTheme.typography.bodyMedium,
                            color = when {
                                !action.enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f)
                                action.destructive -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.onSurface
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
                    if (action.isSwitch) {
                        Switch(checked = action.selected, onCheckedChange = null, enabled = action.enabled)
                    } else if (action.selected) {
                        Text(
                            stringResource(Res.string.ui_on_130011),
                            style = MaterialTheme.typography.labelSmall,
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
    iconOnly: Boolean = false,
) {
    val l10nOn = stringResource(Res.string.common_on)
    val l10nUnavailable = stringResource(Res.string.common_unavailable)
    val tint = when {
        !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
        selected -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurface
    }
    Box(
        modifier
            .heightIn(min = 52.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            // An inset, rounded fill, so an active tool reads as a lit key inside the dock
            // rather than a slab cut against its border.
            .padding(4.dp)
            .background(
                if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f) else Color.Transparent,
                LuminaCorners.Control,
            )
            .semantics {
                // The visible label may be cut to fit its slot; screen readers always get it whole.
                contentDescription = label
                if (selected) stateDescription = l10nOn
                if (!enabled) disabledReason?.let { stateDescription = l10nUnavailable.fill(it) }
            },
        contentAlignment = Alignment.Center,
    ) {
        val text: @Composable () -> Unit = {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Normal),
                color = tint,
                maxLines = 1,
                // A label wider than its slot is cut, centred, rather than spilling to one side.
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
        if (iconOnly) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(LuminaIconSize.Medium))
        } else if (inline) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(LuminaIconSize.Medium))
                text()
            }
        } else {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(vertical = 8.dp),
            ) {
                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(LuminaIconSize.Medium))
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
    val l10nUnavailable = stringResource(Res.string.common_unavailable)
    val interaction = remember { MutableInteractionSource() }
    Row(
        // A 36dp tool in the title bar, with the full 48dp around it to click or tap; the
        // hover and press highlight stays on the visible tool.
        Modifier
            .clickable(interaction, indication = null, enabled = enabled, role = Role.Button, onClickLabel = label, onClick = onClick)
            .semantics {
                if (!showLabel) contentDescription = label
                if (!enabled) disabledReason?.let { stateDescription = l10nUnavailable.fill(it) }
            }
            .minimumInteractiveComponentSize()
            .clip(LuminaCorners.Control)
            .indication(interaction, LocalIndication.current)
            .heightIn(min = 36.dp)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, null, Modifier.size(LuminaIconSize.Small), tint = tint)
        if (showLabel) {
            Text(
                label,
                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Normal),
                color = tint,
                maxLines = 1,
            )
        }
    }
}
