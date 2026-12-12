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
import com.lumina.ui.components.localizedLabel
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.res.*
import com.lumina.ui.text.asString
import com.lumina.ui.text.fill
import com.lumina.ui.theme.LuminaIconSize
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
    val l10nComputer = stringResource(Res.string.home_computer)
    val l10nWorkspace = stringResource(Res.string.session_workspace)
    val l10nWorkspaces = stringResource(Res.string.session_workspaces)
    val l10nOmarchyMenu = stringResource(Res.string.session_omarchy_menu)
    val l10nSearchWindowsAndActions = stringResource(Res.string.session_search_windows_and_actions)
    val l10nWindows = stringResource(Res.string.session_windows)
    val l10nFullScreen = stringResource(Res.string.session_full_screen)
    var toolPage by toolPageState
    var immersive by immersiveState
    var paletteOpen by paletteOpenState
    var notificationsOpen by notificationsOpenState
    val scheme = MaterialTheme.colorScheme
    val fg = scheme.onSurface
    val accent = scheme.primary
    // A Sunshine-only session is CONNECTED before its video exists;
    // the header must not claim more than the stream knows.
    val substate = if (nativeVideo != null) {
        // Recovery owns the full reason and actions; the header keeps the phase concise.
        nativeVideo.status(videoStalled, includeConnectionMessage = false)?.asString()
    } else {
        sunshineDeckSubstate(
            videoOnly = videoOnly,
            companionControls = snapshot?.supported == true,
            videoEnabled = sunshineVideoEnabled,
            identityAvailable = sunshineIdentityAvailable,
            phase = sunshineState.phase,
            error = sunshineError,
            videoStalled = videoStalled,
        )?.let { stringResource(it) }
    }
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
                // Connecting, reconnecting or video off reads where the window name would.
                status = substate,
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
                        hostName ?: l10nComputer,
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
                                ?: l10nWorkspace.fill(workspace.id)
                        } ?: l10nWorkspaces
                        IconButton(onClick = { openToolSection("menu") }) {
                            Icon(
                                com.lumina.ui.components.home.OmarchyHomeIcons.Apps,
                                l10nOmarchyMenu,
                                Modifier.size(LuminaIconSize.Medium),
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
                                    Modifier.size(LuminaIconSize.Small),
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
                substate?.let { substate ->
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
        if (snapshot != null) {
            WorkspaceLayoutPicker(snapshot, enabled, onInvokeAction)
        }
        // The bell lives in Lumina's own header, never over the remote's Waybar.
        if (!phoneBar &&
            snapshot?.supported == true &&
            snapshot.notificationsAvailable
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
                        l10nSearchWindowsAndActions,
                        Modifier.size(LuminaIconSize.Medium),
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
                        l10nWindows,
                        Modifier.size(LuminaIconSize.Medium),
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
                        l10nFullScreen,
                        Modifier.size(LuminaIconSize.Medium),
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
    onChooseDisplay: (() -> Unit)?,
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
    fileTransferSupported: Boolean,
    fileTransferUnavailableReason: String?,
    canUndo: Boolean,
    onUndo: () -> Unit,
    onInvokeAction: (DesktopCompanionAction) -> Unit,
    onOpenSettings: () -> Unit,
    onReconnect: () -> Unit,
    onDisconnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    val l10nPerformanceGraphs = stringResource(Res.string.session_performance_graphs)
    val l10nTurnVideoOff = stringResource(Res.string.session_turn_video_off)
    val l10nTurnVideoOn = stringResource(Res.string.session_turn_video_on)
    val l10nMuteComputerAudio = stringResource(Res.string.session_mute_computer_audio)
    val l10nPlayComputerAudio = stringResource(Res.string.session_play_computer_audio)
    val l10nMakeAScreenFor = stringResource(Res.string.sui_palette_screen_on_title)
    val l10nBackToTheComputer = stringResource(Res.string.session_back_to_the_computer_s_screen)
    val l10nFileTransferIsDisabled = stringResource(Res.string.session_file_transfer_is_disabled)
    val l10nMode = stringResource(Res.string.msg_mode)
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
        onChooseDisplay?.let { choose ->
            add(SessionMenuAction(stringResource(Res.string.common_switch_display), onClick = choose))
        }
        onPerformanceGraphsChange?.let { change ->
            add(
                SessionMenuAction(
                    l10nPerformanceGraphs,
                    selected = performanceGraphsVisible,
                    id = "session-performance-toggle",
                    onClick = { change(!performanceGraphsVisible) },
                ),
            )
        }
        if (compactHeader) {
            add(
                SessionMenuAction(stringResource(Res.string.session_full_screen)) {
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
                label = if (videoEnabled) l10nTurnVideoOff else l10nTurnVideoOn,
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
                        l10nMuteComputerAudio
                    } else {
                        l10nPlayComputerAudio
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
                        l10nMakeAScreenFor
                    } else {
                        l10nBackToTheComputer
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
        !fileTransferEnabled -> fileTransferUnavailableReason ?: l10nFileTransferIsDisabled
        else -> null
    }
    val captureActions = buildList {
        add(
            SessionMenuAction(
                stringResource(Res.string.ui_save_screenshot_e56ce5),
                screenshotUnavailableReason == null,
                screenshotUnavailableReason,
                onClick = { onScreenshot(false) },
            ),
        )
        add(
            SessionMenuAction(
                stringResource(Res.string.ui_copy_screenshot_b4de2a),
                screenshotUnavailableReason == null,
                screenshotUnavailableReason,
                onClick = { onScreenshot(true) },
            ),
        )
        if (fileTransferSupported) {
            add(
                SessionMenuAction(
                    stringResource(Res.string.ui_send_image_b6efd3),
                    sendImageReason == null,
                    sendImageReason,
                    onClick = onSendImage,
                ),
            )
            val remoteFileReason = if (fileTransferEnabled) {
                null
            } else {
                fileTransferUnavailableReason ?: l10nFileTransferIsDisabled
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
                            stringResource(Res.string.ui_file_transfers_d65ed3),
                            onClick = show,
                        ),
                    )
                }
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
                        stringResource(Res.string.sui_pointer_mode),
                        com.lumina.ui.components.home.OmarchyHomeIcons.Pointer,
                        SunshinePointerMode.entries.map { mode ->
                            SessionMenuAction(
                                mode.localizedLabel(),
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
                if (snapshot?.supported == true) {
                    SessionMenuAction(stringResource(Res.string.ui_search_bce064)) {
                        paletteOpen = true
                    } to com.lumina.ui.components.home.OmarchyHomeIcons.Search
                } else {
                    null
                },
                snapshot?.notifications?.takeIf {
                    snapshot.notificationsAvailable
                }?.let { notes ->
                    SessionMenuAction(
                        if (notes.isEmpty()) {
                            stringResource(Res.string.session_notifications)
                        } else {
                            stringResource(Res.string.sui_notifications_count, notes.size)
                        },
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
                    stringResource(Res.string.common_more),
                    Modifier.size(LuminaIconSize.Medium),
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
