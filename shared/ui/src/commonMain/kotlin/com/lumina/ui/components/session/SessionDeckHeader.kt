package com.lumina.ui.components.session
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.*
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.*
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.engine.sunshine.SunshineStreamState
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

/** The deck's top bar: workspaces or the phone bar, the stream sub-state, search, Windows and the ⋯ menu. */
@Composable
internal fun SessionDeckHeader(
    snapshot: DesktopCompanionSnapshot?,
    enabled: Boolean,
    phoneBar: Boolean,
    compactHeader: Boolean,
    hostName: String?,
    nativeVideo: NativeDeckVideo?,
    videoOnly: Boolean,
    sunshineVideoEnabled: Boolean,
    sunshineIdentityAvailable: Boolean,
    sunshineState: SunshineStreamState,
    sunshineError: String?,
    videoStalled: Boolean,
    loading: Boolean,
    toolPageState: MutableState<String?>,
    immersiveState: MutableState<Boolean>,
    paletteOpenState: MutableState<Boolean>,
    notificationsOpenState: MutableState<Boolean>,
    openToolSection: (String) -> Unit,
    goToWorkspace: (Int) -> Unit,
    openWindows: () -> Unit,
    onInvokeAction: (DesktopCompanionAction) -> Unit,
    onDisconnect: () -> Unit,
    onDismiss: () -> Unit,
    moreMenu: @Composable () -> Unit,
) {
    var toolPage by toolPageState
    var immersive by immersiveState
    var paletteOpen by paletteOpenState
    var notificationsOpen by notificationsOpenState
    val scheme = MaterialTheme.colorScheme
    val fg = scheme.onSurface
    val accent = scheme.primary
    Row(
        Modifier.fillMaxWidth().background(scheme.surface).heightIn(min = 56.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (phoneBar && snapshot != null) {
            CompanionPhoneBar(
                snapshot = snapshot,
                enabled = enabled,
                accent = accent,
                fg = fg,
                onMenu = { openToolSection("menu") },
                onWorkspace = goToWorkspace,
                onWindows = openWindows,
                onCycleWindow = { step ->
                    companionWindowNeighbor(snapshot, step)?.let {
                        onInvokeAction(
                            DesktopCompanionAction("focus_window", it.address).scopedTo(snapshot),
                        )
                    }
                },
                modifier = Modifier.weight(1f),
            )
        } else {
            Row(
                Modifier.weight(1f).padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // The workspace strip says where you are; the name only titles
                // headers that have nothing else on the left.
                if (compactHeader || snapshot == null) {
                    Text(
                        hostName ?: "Computer",
                        Modifier.widthIn(max = if (compactHeader) 120.dp else 180.dp),
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                when {
                    // One chip instead of a cell per workspace (RVW-R): the
                    // overview is where narrow headers manage workspaces. The chip
                    // needs the semantic-action capability (N08), not just any
                    // snapshot — a Sunshine-only placeholder has nothing to manage.
                    // Phones switch workspaces from the row in their bottom
                    // controls; the chip would only repeat it.
                    compactHeader && enabled && prefersOnScreenKeyboard -> Unit
                    compactHeader && enabled -> {
                        val activeWorkspace = snapshot?.workspaces?.firstOrNull { it.active && it.id > 0 }
                        val workspaceLabel = activeWorkspace?.let { workspace ->
                            workspace.name.takeIf { it.isNotBlank() && it != workspace.id.toString() }
                                ?: "Workspace ${workspace.id}"
                        } ?: "Workspaces"
                        IconButton(onClick = { openToolSection("menu") }) {
                            Icon(
                                com.lumina.ui.components.home.OmarchyHomeIcons.Apps,
                                "Omarchy menu",
                                Modifier.size(18.dp),
                                tint = accent,
                            )
                        }
                        com.lumina.ui.components.LuminaTooltip(
                            stringResource(Res.string.ui_open_windows_overview_a64fcc),
                        ) {
                            OmarchyTextButton(
                                onClick = { toolPage = "overview" },
                                modifier = Modifier.heightIn(min = 48.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp),
                            ) {
                                Icon(
                                    com.lumina.ui.components.home.OmarchyHomeIcons.Monitor,
                                    null,
                                    Modifier.size(16.dp),
                                    tint = fg,
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    workspaceLabel,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    // Wide headers keep the strip; a narrow header without the
                    // capability shows nothing between the name and the substate.
                    !compactHeader || snapshot == null -> CompanionWorkspaceStrip(
                        snapshot,
                        enabled,
                        onSelect = goToWorkspace,
                        onMenu = { openToolSection("menu") },
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                // A Sunshine-only session is CONNECTED before its video exists;
                // the header must not claim more than the stream knows.
                (
                    if (nativeVideo != null) {
                        nativeVideo.status
                    } else {
                        sunshineDeckSubstate(
                            videoOnly = videoOnly,
                            companionControls = snapshot?.supported == true,
                            videoEnabled = sunshineVideoEnabled,
                            identityAvailable = sunshineIdentityAvailable,
                            phase = sunshineState.phase,
                            error = sunshineError,
                            videoStalled = videoStalled,
                        )
                    }
                    )?.let { substate ->
                    Text(
                        substate,
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        // The bell lives in Lumina's own header, never over the remote's Waybar.
        if (!phoneBar &&
            snapshot?.supported == true &&
            snapshot.notificationsAvailable &&
            snapshot.notifications != null
        ) {
            CompanionNotificationBell(
                count = snapshot.notifications.size,
                available = snapshot.notificationsAvailable,
                open = notificationsOpen,
                onToggle = { notificationsOpen = !notificationsOpen },
                tint = fg,
            )
        }
        if (!phoneBar && snapshot?.supported == true) {
            com.lumina.ui.components.LuminaTooltip(
                stringResource(Res.string.ui_search_ctrl_alt_space_dc94c7),
            ) {
                IconButton(onClick = { paletteOpen = true }) {
                    Icon(
                        com.lumina.ui.components.home.OmarchyHomeIcons.Search,
                        "Search windows and actions",
                        Modifier.size(20.dp),
                        tint = fg,
                    )
                }
            }
            // Windows sits in the header beside search, so nothing floats over the desktop.
            com.lumina.ui.components.LuminaTooltip(
                stringResource(Res.string.ui_windows_ctrl_alt_w_3b468b),
            ) {
                IconButton(onClick = openWindows, modifier = Modifier.testTag("session-windows")) {
                    Icon(
                        com.lumina.ui.components.home.OmarchyHomeIcons.Grid,
                        "Windows",
                        Modifier.size(20.dp),
                        tint = fg,
                    )
                }
            }
        }
        val connecting = (loading && snapshot == null) ||
            (
                nativeVideo == null &&
                    sunshineVideoEnabled &&
                    sunshineIdentityAvailable &&
                    sunshineError == null &&
                    sunshineState.phase in
                    listOf(
                        com.lumina.engine.sunshine.SunshineStreamPhase.IDLE,
                        com.lumina.engine.sunshine.SunshineStreamPhase.WAITING_FOR_SURFACE,
                        com.lumina.engine.sunshine.SunshineStreamPhase.CONNECTING,
                    )
                )
        if (connecting) {
            OmarchyTextButton(onClick = {
                onDisconnect()
                onDismiss()
            }) { Text(stringResource(Res.string.cancel)) }
        } else {
            // Narrow headers keep the row short: full screen lives in the menu (RVW-R).
            if (!compactHeader) {
                IconButton(onClick = { immersive = true }) {
                    Icon(
                        com.lumina.ui.components.home.OmarchyHomeIcons.Fullscreen,
                        "Full screen",
                        Modifier.size(20.dp),
                        tint = fg,
                    )
                }
            }
            Box {
                moreMenu()
            }
        }
    }
}

/** The ⋯ menu: view, capture and pointer groups, then the session's own actions. */
@Composable
internal fun SessionDeckMoreMenu(
    snapshot: DesktopCompanionSnapshot?,
    enabled: Boolean,
    phoneBar: Boolean,
    compactHeader: Boolean,
    immersiveState: MutableState<Boolean>,
    paletteOpenState: MutableState<Boolean>,
    notificationsOpenState: MutableState<Boolean>,
    keyboardRequestState: MutableState<Int>,
    fitRequestState: MutableIntState,
    pointerModeState: MutableState<SunshinePointerMode>,
    selectedPointerMode: SunshinePointerMode,
    keyboardLabel: String,
    literalGate: StreamKeyboardGate,
    keyboardUnavailableReason: String?,
    literalInputEnabled: Boolean,
    nativeVideo: NativeDeckVideo?,
    videoEnabled: Boolean,
    changeVideo: (Boolean) -> Unit,
    virtualDisplayLab: Boolean,
    displayTarget: String,
    performanceGraphsVisible: Boolean,
    onPerformanceGraphsChange: ((Boolean) -> Unit)?,
    screenshotUnavailableReason: String?,
    onScreenshot: (Boolean) -> Unit,
    onSendImage: () -> Unit,
    onSendFile: (() -> Unit)?,
    onBrowseRemoteFiles: (() -> Unit)?,
    onShowFileTransfers: (() -> Unit)?,
    fileTransferCount: Int,
    fileTransferEnabled: Boolean,
    fileTransferUnavailableReason: String?,
    canUndo: Boolean,
    onUndo: () -> Unit,
    onInvokeAction: (DesktopCompanionAction) -> Unit,
    onOpenSettings: () -> Unit,
    onReconnect: () -> Unit,
    onDisconnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    var immersive by immersiveState
    var paletteOpen by paletteOpenState
    var notificationsOpen by notificationsOpenState
    var keyboardRequest by keyboardRequestState
    var fitRequest by fitRequestState
    var pointerMode by pointerModeState
    val scheme = MaterialTheme.colorScheme
    val fg = scheme.onSurface
    val accent = scheme.primary
    val viewActions = buildList {
        onPerformanceGraphsChange?.let { change ->
            add(
                SessionMenuAction(
                    "Performance graphs",
                    selected = performanceGraphsVisible,
                    id = "session-performance-toggle",
                    onClick = { change(!performanceGraphsVisible) },
                ),
            )
        }
        if (compactHeader) {
            add(
                SessionMenuAction(stringResource(Res.string.ui_full_screen_d15f88)) {
                    immersive =
                        true
                },
            )
        }
        // A physical keyboard is at hand on a desktop; this is for Super and friends.
        if (!phoneBar && !prefersOnScreenKeyboard) {
            add(
                SessionMenuAction(
                    keyboardLabel,
                    literalGate.enabled,
                    keyboardUnavailableReason,
                ) {
                    keyboardRequest++
                },
            )
        }
        add(
            SessionMenuAction(stringResource(Res.string.ui_fit_desktop_264c45)) {
                if (nativeVideo != null) nativeVideo.onFit() else fitRequest++
            },
        )
        add(
            SessionMenuAction(
                label = if (videoEnabled) "Turn video off" else "Turn video on",
                id = "session-video-toggle",
                enabled = nativeVideo?.let {
                    it.connected && !it.changing
                } ?: true,
                onClick = { changeVideo(!videoEnabled) },
            ),
        )
        if (nativeVideo?.audioSupported == true) {
            add(
                SessionMenuAction(
                    label = if (nativeVideo.audioEnabled) {
                        "Mute computer audio"
                    } else {
                        "Play computer audio"
                    },
                    enabled = nativeVideo.connected && videoEnabled,
                    onClick = nativeVideo.onToggleAudio,
                ),
            )
        }
        if (snapshot?.supported == true && enabled && virtualDisplayLab) {
            add(
                SessionMenuAction(
                    label = if (snapshot.virtualDisplay ==
                        null
                    ) {
                        "Make a screen for this device"
                    } else {
                        "Back to the computer’s screen"
                    },
                    onClick = {
                        val action = if (snapshot.virtualDisplay == null) {
                            virtualDisplayAction(displayTarget)
                        } else {
                            virtualDisplayOffAction()
                        }
                        onInvokeAction(action.scopedTo(snapshot))
                    },
                ),
            )
        }
    }
    val sendImageReason = when {
        !fileTransferEnabled -> fileTransferUnavailableReason ?: "File transfer is disabled."
        else -> null
    }
    val captureActions = listOf(
        SessionMenuAction(
            stringResource(Res.string.ui_save_screenshot_e56ce5),
            screenshotUnavailableReason == null,
            screenshotUnavailableReason,
            onClick = { onScreenshot(false) },
        ),
        SessionMenuAction(
            stringResource(Res.string.ui_copy_screenshot_b4de2a),
            screenshotUnavailableReason == null,
            screenshotUnavailableReason,
            onClick = { onScreenshot(true) },
        ),
        SessionMenuAction(
            stringResource(Res.string.ui_send_image_b6efd3),
            sendImageReason == null,
            sendImageReason,
            onClick = onSendImage,
        ),
    ) + buildList {
        val remoteFileReason = if (fileTransferEnabled) {
            null
        } else {
            fileTransferUnavailableReason ?: "File transfer is disabled."
        }
        onSendFile?.let { send ->
            add(
                SessionMenuAction(
                    stringResource(Res.string.ui_send_file_b6c178),
                    remoteFileReason == null,
                    remoteFileReason,
                    onClick = send,
                ),
            )
        }
        onBrowseRemoteFiles?.let { browse ->
            add(
                SessionMenuAction(
                    stringResource(Res.string.ui_browse_remote_files_91539c),
                    remoteFileReason == null,
                    remoteFileReason,
                    onClick = browse,
                ),
            )
        }
        if (fileTransferCount > 0) {
            onShowFileTransfers?.let { show ->
                add(
                    SessionMenuAction(
                        stringResource(Res.string.ui_file_transfers_f8257d),
                        onClick = show,
                    ),
                )
            }
        }
    }
    SessionMoreMenu(
        groups = buildList {
            add(
                SessionMenuGroup(
                    stringResource(Res.string.ui_view_69bd4e),
                    com.lumina.ui.components.home.OmarchyHomeIcons.Computer,
                    viewActions,
                    id = "session-view",
                ),
            )
            add(
                SessionMenuGroup(
                    stringResource(Res.string.ui_capture_share_3da814),
                    com.lumina.ui.components.home.OmarchyHomeIcons.Camera,
                    captureActions,
                ),
            )
            if (literalInputEnabled) {
                add(
                    SessionMenuGroup(
                        stringResource(Res.string.ui_pointer_bc5de0),
                        com.lumina.ui.components.home.OmarchyHomeIcons.Pointer,
                        SunshinePointerMode.entries.map { mode ->
                            SessionMenuAction(
                                "${mode.name} mode",
                                selected =
                                selectedPointerMode == mode,
                            ) {
                                pointerMode = mode
                                nativeVideo?.onTouchModeChange?.invoke(
                                    mode == SunshinePointerMode.Touch,
                                )
                            }
                        },
                    ),
                )
            }
        },
        // On the phone bar, search and notifications ride the ⋯ menu.
        leading = if (phoneBar) {
            listOfNotNull(
                SessionMenuAction(stringResource(Res.string.ui_search_bce064)) {
                    paletteOpen = true
                } to
                    com.lumina.ui.components.home.OmarchyHomeIcons.Search,
                snapshot?.notifications?.takeIf {
                    snapshot.notificationsAvailable
                }?.let { notes ->
                    SessionMenuAction(
                        stringResource(Res.string.ui_notifications_753a22) +
                            if (notes.isEmpty()) "" else " · ${notes.size}",
                    ) { notificationsOpen = true } to
                        com.lumina.ui.components.home.OmarchyHomeIcons.Bell
                },
            )
        } else {
            emptyList()
        },
        undo = if (canUndo &&
            enabled
        ) {
            SessionMenuAction(stringResource(Res.string.ui_undo_39fc72), onClick = onUndo)
        } else {
            null
        },
        onSettings = onOpenSettings,
        onReconnect = onReconnect,
        onDisconnect = {
            onDisconnect()
            onDismiss()
        },
    ) { open ->
        IconButton(onClick = open, modifier = Modifier.testTag("session-more")) {
            Box {
                Icon(
                    com.lumina.ui.components.home.OmarchyHomeIcons.More,
                    stringResource(Res.string.ux_more),
                    Modifier.size(20.dp),
                    tint = fg,
                )
                if (phoneBar && snapshot?.notifications?.isNotEmpty() == true) {
                    Box(
                        Modifier.align(Alignment.TopEnd).size(7.dp)
                            .background(accent, androidx.compose.foundation.shape.CircleShape),
                    )
                }
            }
        }
    }
}
