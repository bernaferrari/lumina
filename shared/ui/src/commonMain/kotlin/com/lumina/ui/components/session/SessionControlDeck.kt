package com.lumina.ui.components.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.lumina.domain.model.CompanionDeckLayout
import com.lumina.domain.model.CompanionFavorite
import com.lumina.domain.model.SessionDiagnosticReport
import com.lumina.engine.protocol.*
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.engine.sunshine.SunshineStreamController
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.engine.sunshine.SunshineStreamState
import com.lumina.ui.components.OmarchyDropdownMenu
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.platform.NativeVideoOverlay
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.platform.reducedMotionRequested
import com.lumina.ui.res.*
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

/** A touch-sized companion to Omarchy's framed windows and command menu. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SessionControlDeck(
    visible: Boolean,
    snapshot: DesktopCompanionSnapshot?,
    loading: Boolean,
    errorMessage: String?,
    watchOnly: Boolean,
    onRefresh: () -> Unit,
    onReconnect: () -> Unit = onRefresh,
    onDismiss: () -> Unit,
    // Ends the session itself; onDismiss only closes the deck.
    onDisconnect: () -> Unit,
    onInvokeAction: (DesktopCompanionAction) -> Unit,
    onPreview: () -> Unit = {},
    preview: DesktopCompanionPreview? = null,
    previewLoading: Boolean = false,
    previewError: String? = null,
    sunshineController: SunshineStreamController? = null,
    sunshineState: SunshineStreamState = SunshineStreamState(),
    sunshineVideoEnabled: Boolean = true,
    /** Live frame-stall side-channel: frames stopped while the connection stayed CONNECTED. */
    videoStalled: Boolean = false,
    onSunshineVideoEnabledChange: (Boolean) -> Unit = {},
    sunshineIdentityAvailable: Boolean = false,
    sunshinePairing: Boolean = false,
    sunshinePairingPin: String? = null,
    sunshineHost: String? = null,
    sunshineError: String? = null,
    /** The session's authenticated connection can carry literal input with the Sunshine stream stopped. */
    sessionInputAvailable: Boolean = false,
    /** Literal input delivery over the session connection (video-free companion route). */
    onSessionInput: (List<SunshineInputEvent>) -> Unit = {},
    /** Session-owned submitted-text records (N03), keyed by composer target. */
    textSubmissions: Map<String, List<com.lumina.ui.viewmodel.session.SessionTextSubmission>> = emptyMap(),
    onSubmitText: (target: String, text: String, onDecided: (String?) -> Unit) -> Unit = { _, _, _ -> },
    onRetryText: (target: String, opId: String, onDecided: (String?) -> Unit) -> Unit = { _, _, _ -> },
    onDismissText: (target: String, opId: String) -> Unit = { _, _ -> },
    /** The explicit unbound opt-in for a companion-bound record: send its text to whatever is focused NOW. */
    onSendToCurrentText: (target: String, opId: String, onDecided: (String?) -> Unit) -> Unit = { _, _, _ -> },
    /** ONE consolidated raw-input interruption line (null hides it). */
    inputInterruption: com.lumina.ui.viewmodel.session.LiteralInputInterruption? = null,
    onDismissInputInterruption: () -> Unit = {},
    textSubmitAvailable: Boolean = true,
    onProbeSunshine: () -> Unit = {},
    onBeginSunshinePairing: () -> Unit = {},
    onCancelSunshinePairing: () -> Unit = {},
    onStartSunshine: () -> Unit = {},
    onStopSunshine: () -> Unit = {},
    onScreenshot: (Boolean) -> Unit = {},
    screenshotBusy: Boolean = false,
    onSendImage: () -> Unit = {},
    fileTransferEnabled: Boolean = true,
    fileTransferUnavailableReason: String? = null,
    actionStatus: String? = null,
    canUndo: Boolean = false,
    onUndo: () -> Unit = {},
    fullScreen: Boolean = false,
    hostName: String? = null,
    /** Stable computer/session id: picker state keys on it, never on the display name (N11). */
    hostId: String? = null,
    favorites: List<CompanionFavorite> = emptyList(),
    onToggleFavorite: (CompanionFavorite) -> Unit = {},
    onMoveFavorite: (String, Int) -> Unit = { _, _ -> },
    deckLayout: CompanionDeckLayout = CompanionDeckLayout.AUTO,
    onDeckLayoutChange: (CompanionDeckLayout) -> Unit = {},
    diagnosticReport: SessionDiagnosticReport? = null,
    diagnosticsAdvanced: Boolean = false,
    onDiagnosticRetry: (() -> Unit)? = null,
    onDiagnosticReconnect: (() -> Unit)? = null,
    /** Resolved once by the session (RVW-U/N10): host colors when match-host is on, else the viewer's local scheme. The deck never re-decides. */
    sessionColorScheme: androidx.compose.material3.ColorScheme = MaterialTheme.colorScheme,
    modifier: Modifier = Modifier,
    videoSurface: (@Composable () -> Unit)? = null,
    nativeVideo: NativeDeckVideo? = null,
    /** The computer runs Sunshine without Lumina: show its stream, no desktop controls. */
    videoOnly: Boolean = false,
    /** Experimental config-file flags (RVW-H/RVW-I): virtual-output actions and the lock-screen password box. */
    virtualDisplayLab: Boolean = false,
    unlockLab: Boolean = false,
    /** Consent for host-notification banner popups; the quiet indicator and inbox show either way (RVW-W). */
    notificationBanners: Boolean = false,
    onNotificationBannersChange: (Boolean) -> Unit = {},
    /** Per-computer consent for reading notification CONTENT (N06); the count and indicator stay either way. */
    notificationContent: Boolean = false,
    onNotificationContentChange: (Boolean) -> Unit = {},
    performanceComparison: com.lumina.ui.viewmodel.session.StreamPerformanceState =
        com.lumina.ui.viewmodel.session.StreamPerformanceState(),
    onStartPerformanceComparison: () -> Unit = {},
    onCancelPerformanceComparison: () -> Unit = {},
    onApplyPerformanceMode: (String) -> Unit = {},
    windowsPinned: Boolean = false,
    onWindowsPinnedChange: (Boolean) -> Unit = {},
    onWindowsDockingTransitionChange: (Boolean) -> Unit = {},
    reduceMotion: Boolean = reducedMotionRequested(),
) {
    if (!visible) return
    val videoEnabled = nativeVideo?.enabled ?: sunshineVideoEnabled
    val changeVideo = nativeVideo?.onEnabledChange ?: onSunshineVideoEnabledChange
    val remoteSnapshot = snapshot ?: DesktopCompanionSnapshot(schema = 1, supported = false, videoEnabled = videoEnabled)
    LaunchedEffect(videoOnly, fullScreen, sunshineIdentityAvailable, nativeVideo != null) {
        // A Sunshine-only session has no companion engine to poll. Probe once
        // when unpaired so its pairing controls know whether the host is up.
        // A paired session starts its stream from the connection owner, where
        // that attempt also supplies the bounded offline error.
        if (videoOnly) {
            if (sunshineVideoEnabled && !sunshineIdentityAvailable) onProbeSunshine()
        } else {
            onRefresh()
            if (fullScreen && nativeVideo == null) onProbeSunshine()
            while (true) {
                delay(2_000)
                onRefresh()
            }
        }
    }
    var pointerMode by rememberSaveable {
        mutableStateOf(if (prefersOnScreenKeyboard) SunshinePointerMode.Trackpad else SunshinePointerMode.Touch)
    }
    val selectedPointerMode = nativeVideo?.let {
        if (it.touchMode) SunshinePointerMode.Touch else SunshinePointerMode.Trackpad
    } ?: pointerMode
    var fitRequest by remember { mutableIntStateOf(0) }
    var toolPage by rememberSaveable { mutableStateOf<String?>(null) }
    var sidebarShown by rememberSaveable { mutableStateOf(false) }
    val sidebarVisibility = remember { MutableTransitionState(false) }
    // Picker state keys on the stable computer id + generation, never the
    // display name (N11): a rename keeps the search and pending selection.
    val windowPickerState = remember(hostId, snapshot?.generation) { WindowPickerState() }
    val selectionScope = rememberCoroutineScope()
    val selection = remember(selectionScope, hostId, snapshot?.generation) { SessionSelectionCoordinator(selectionScope) }
    var immersive by rememberSaveable { mutableStateOf(false) }
    var paletteOpen by remember { mutableStateOf(false) }
    // Super held on this keyboard is held on the remote too; show it, as Hyprland users rely on it.
    var superHeld by remember { mutableStateOf(false) }
    val windowFocused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(windowFocused) { if (!windowFocused) superHeld = false }
    val pages = rememberSaveableStateHolder()
    val scheme = sessionColorScheme
    val fg = scheme.onSurface
    val accent = scheme.primary
    val bg = scheme.background
    val capabilities = sessionControlCapabilities(
        snapshot = snapshot,
        watchOnly = watchOnly,
        errorMessage = errorMessage,
        sunshineControllerAvailable = sunshineController != null,
        sunshineStreamLive = sunshineState.phase == com.lumina.engine.sunshine.SunshineStreamPhase.STREAMING,
        sessionConnectionAvailable = sessionInputAvailable,
    )
    // Companion-API actions (windows, workspaces, shortcuts); needs snapshot.supported.
    val enabled = capabilities.semanticActionsEnabled
    // One selection owner (N11): snapshots are reported to the coordinator,
    // whose single timeout replaces the deck's and the picker's separate timers.
    val windowChanging = selection.requested != null
    LaunchedEffect(snapshot, enabled) { selection.observe(snapshot, enabled) }
    LaunchedEffect(selection.accepted) {
        if (selection.accepted != null && toolPage == "overview") toolPage = null
    }
    // Raw keyboard/pointer input; rides the live Sunshine stream or the session connection.
    val literalInputEnabled = capabilities.literalInputEnabled
    // The deck-level literal gate: one enablement decision shared by the
    // command-palette chords and the lock-screen password box, matching the
    // remote's. It never routes: every batch goes to the session-owned
    // dispatcher, which picks the transport once per batch from live state.
    val literalGate = streamKeyboardGate(
        sessionInputEnabled = literalInputEnabled,
        companionConnectionAvailable = sessionInputAvailable,
        controllerAvailable = sunshineController != null,
        streamLive = sunshineState.phase == com.lumina.engine.sunshine.SunshineStreamPhase.STREAMING,
    )
    // One dispatcher for every literal sender here: palette chords and the
    // lock-screen password — each batch whole, straight to the session entry.
    val sendLiteral: (List<SunshineInputEvent>) -> Unit = onSessionInput
    val controlsUnavailableReason = companionControlsUnavailableReason(snapshot, watchOnly, errorMessage)
    val screenshotUnavailableReason = when {
        screenshotBusy -> "A screenshot is already being captured."
        nativeVideo != null -> when {
            !nativeVideo.enabled -> "Video is turned off."
            !nativeVideo.live -> "Live video is not streaming."
            else -> null
        }
        sunshineController == null -> "Live video is unavailable."
        !sunshineVideoEnabled -> "Video is turned off."
        sunshineState.phase != com.lumina.engine.sunshine.SunshineStreamPhase.STREAMING -> "Live video is not streaming."
        else -> null
    }
    fun goToWorkspace(id: Int) {
        val current = snapshot ?: return
        companionWorkspaceTargetAction(current, enabled, id)?.let { onInvokeAction(it.scopedTo(current)) }
    }
    // The virtual-output entries ride the experimental flag for the palette, the window
    // picker and the connection menu alike (RVW-H).
    androidx.compose.runtime.CompositionLocalProvider(LocalVirtualDisplayLab provides virtualDisplayLab) {
        MaterialTheme(colorScheme = scheme, typography = fineControlTypography()) {
            if (paletteOpen && snapshot != null) {
                // Chords ride whichever literal route is live — the stream, or the session connection.
                CompanionCommandPalette(
                    snapshot,
                    enabled,
                    onInvoke = onInvokeAction,
                    onDismiss = { paletteOpen = false },
                    onChord = literalGate.takeIf { it.enabled && !watchOnly }
                        ?.let { { chord: List<SunshineInputEvent> -> sendLiteral(chord) } },
                )
            }
            Surface(
                modifier.onKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                        when {
                            toolPage != null -> {
                                toolPage = null
                                true
                            }
                            immersive -> {
                                immersive = false
                                true
                            }
                            else -> false
                        }
                    } else {
                        false
                    }
                }.fillMaxWidth().then(if (fullScreen) Modifier.fillMaxHeight() else Modifier.heightIn(min = 420.dp)),
                color = bg,
                contentColor = fg,
            ) {
                BoxWithConstraints {
                    val toolHeight = maxHeight
                    val toolWidth = maxWidth
                    val density = androidx.compose.ui.platform.LocalDensity.current
                    val displayTarget = remember(toolWidth, toolHeight, density) {
                        with(density) { clientDisplayTarget(toolWidth.roundToPx(), toolHeight.roundToPx(), density.density) }
                    }
                    androidx.compose.runtime.CompositionLocalProvider(LocalClientDisplayTarget provides displayTarget) {
                        val wideWindows = maxWidth >= 900.dp && maxHeight >= 480.dp
                        val compactHeader = compactSessionHeader(maxWidth)
                        val pinnedWindows = windowsPinned && snapshot?.supported == true
                        val pinnedWidth = minOf(300.dp, maxWidth / 2)
                        val dockingFraction by animateFloatAsState(
                            targetValue = if (pinnedWindows) 1f else 0f,
                            animationSpec = if (reduceMotion) snap() else tween(180, easing = FastOutSlowInEasing),
                            label = "Windows docking",
                        )
                        val dockingActive = kotlin.math.abs(dockingFraction - if (pinnedWindows) 1f else 0f) > .0001f
                        SideEffect { onWindowsDockingTransitionChange(dockingActive) }
                        var videoAreaTop by remember { mutableStateOf(if (immersive) 0.dp else 56.dp) }
                        var videoAreaHeight by remember { mutableStateOf((toolHeight - videoAreaTop).coerceAtLeast(0.dp)) }
                        val docking = windowDockingGeometry(dockingFraction, pinnedWidth, videoAreaTop, videoAreaHeight, immersive)
                        val showSidebar = sidebarShown &&
                            !pinnedWindows &&
                            !immersive &&
                            toolPage == null &&
                            snapshot?.supported == true
                        sidebarVisibility.targetState = pinnedWindows || showSidebar
                        fun openWindows() {
                            if (pinnedWindows) {
                                onWindowsPinnedChange(false)
                                sidebarShown = false
                            } else {
                                val navigation = deckWindowsNavigation(wideWindows || sidebarShown, sidebarShown, toolPage)
                                sidebarShown = navigation.sidebarShown
                                toolPage = navigation.toolPage
                            }
                        }
                        fun pinWindows() {
                            sidebarShown = false
                            toolPage = null
                            onWindowsPinnedChange(true)
                        }
                        // Deck shortcuts are read before the video's keyboard capture, so they never
                        // reach the remote. This box sits inside the layout so the Windows shortcut can
                        // share the same adaptive routing as the Windows button (RVW-F).
                        Box(
                            Modifier.fillMaxSize().onPreviewKeyEvent { event ->
                                superHeld =
                                    if (event.key == Key.MetaLeft || event.key == Key.MetaRight) {
                                        event.type == KeyEventType.KeyDown
                                    } else {
                                        event.isMetaPressed
                                    }
                                when (val shortcut = deckShortcut(event)) {
                                    null -> false
                                    is DeckShortcut.Workspace -> {
                                        goToWorkspace(shortcut.id)
                                        true
                                    }
                                    is DeckShortcut.StepWorkspace -> {
                                        adjacentWorkspace(snapshot, shortcut.delta)?.let(::goToWorkspace)
                                        true
                                    }
                                    DeckShortcut.Palette -> {
                                        if (snapshot?.supported == true) paletteOpen = true
                                        true
                                    }
                                    DeckShortcut.Windows -> {
                                        openWindows()
                                        true
                                    }
                                }
                            },
                        ) {
                            // Quiet by default (RVW-W): indicator + inbox only for a real companion
                            // host — never the Sunshine-only placeholder (N08) — and only while the
                            // host's notification daemon is readable; banners additionally need consent.
                            if (snapshot?.supported == true && snapshot.notificationsAvailable) {
                                CompanionNotifications(
                                    notifications = snapshot.notifications,
                                    available = snapshot.notificationsAvailable,
                                    bannersEnabled = notificationBanners,
                                    onBannersEnabledChange = onNotificationBannersChange,
                                    contentEnabled = notificationContent,
                                    onContentEnabledChange = onNotificationContentChange,
                                    modifier = Modifier.align(Alignment.TopEnd).padding(top = 64.dp, end = 12.dp).zIndex(3f),
                                )
                            }
                            if (notificationBanners && snapshot?.supported == true) {
                                CompanionNotificationToasts(
                                    snapshot.notifications,
                                    Modifier.align(Alignment.TopEnd).padding(top = 118.dp, end = 12.dp).zIndex(3f),
                                )
                            }
                            if (snapshot?.locked == true) {
                                // Unlocking rides whichever literal route is live, video or not.
                                Box(
                                    Modifier.fillMaxSize().zIndex(4f).background(bg.copy(alpha = 0.72f)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CompanionLockScreen(
                                        hostName = hostName ?: "This computer",
                                        onUnlock = literalGate.takeIf { it.enabled && !watchOnly }?.let {
                                            { password -> sendLiteral(streamTextSubmission(password) + streamKeyChord(0x0D)) }
                                        },
                                        allowPasswordEntry = unlockLab,
                                    )
                                }
                            }
                            androidx.compose.animation.AnimatedVisibility(
                                visible = superHeld && snapshot?.supported == true,
                                enter = androidx.compose.animation.fadeIn(),
                                exit = androidx.compose.animation.fadeOut(),
                                modifier = Modifier.align(Alignment.TopCenter).padding(top = 64.dp).zIndex(2f),
                            ) {
                                Row(
                                    Modifier.background(
                                        accent,
                                        androidx.compose.foundation.shape.RoundedCornerShape(3.dp),
                                    ).padding(horizontal = 10.dp, vertical = 5.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Icon(
                                        com.lumina.ui.components.home.OmarchyHomeIcons.Command,
                                        null,
                                        Modifier.size(13.dp),
                                        tint = scheme.onPrimary,
                                    )
                                    Text("Super", style = MaterialTheme.typography.labelMedium, color = scheme.onPrimary)
                                }
                            }
                            Column(Modifier.fillMaxSize()) {
                                if (!immersive) {
                                    Row(
                                        Modifier.fillMaxWidth().background(scheme.surface).heightIn(min = 56.dp).padding(horizontal = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Row(
                                            Modifier.weight(1f).padding(start = 12.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                                        ) {
                                            Text(
                                                hostName ?: "Computer",
                                                Modifier.widthIn(max = if (compactHeader) 120.dp else 180.dp),
                                                style = MaterialTheme.typography.titleSmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            when {
                                                // One chip instead of a cell per workspace (RVW-R): the
                                                // overview is where narrow headers manage workspaces. The chip
                                                // needs the semantic-action capability (N08), not just any
                                                // snapshot — a Sunshine-only placeholder has nothing to manage.
                                                compactHeader && enabled -> {
                                                    val activeWorkspace = snapshot?.workspaces?.firstOrNull { it.active && it.id > 0 }
                                                    val workspaceLabel = activeWorkspace?.let { workspace ->
                                                        workspace.name.takeIf { it.isNotBlank() && it != workspace.id.toString() }
                                                            ?: "Workspace ${workspace.id}"
                                                    } ?: "Workspaces"
                                                    com.lumina.ui.components.LuminaTooltip("Open windows overview") {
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
                                                    onSelect = ::goToWorkspace,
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
                                        if (snapshot?.supported == true) {
                                            com.lumina.ui.components.LuminaTooltip("Search · Ctrl+Alt+Space") {
                                                IconButton(onClick = { paletteOpen = true }) {
                                                    Icon(
                                                        com.lumina.ui.components.home.OmarchyHomeIcons.Search,
                                                        "Search windows and actions",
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
                                            }) { Text("Cancel") }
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
                                            var connectionMenu by remember { mutableStateOf(false) }
                                            Box {
                                                IconButton(onClick = { connectionMenu = true }) {
                                                    Icon(
                                                        com.lumina.ui.components.home.OmarchyHomeIcons.More,
                                                        stringResource(Res.string.ux_more),
                                                        Modifier.size(20.dp),
                                                        tint = fg,
                                                    )
                                                }
                                                OmarchyDropdownMenu(connectionMenu, { connectionMenu = false }) {
                                                    val toolsAvailable = snapshot?.supported == true
                                                    if (toolsAvailable) {
                                                        DropdownMenuItem(text = { Text(stringResource(Res.string.ux_actions)) }, onClick = {
                                                            connectionMenu =
                                                                false
                                                            toolPage = "deck"
                                                        })
                                                        DropdownMenuItem(text = {
                                                            Text(stringResource(Res.string.ux_apps_menu))
                                                        }, onClick = {
                                                            connectionMenu =
                                                                false
                                                            toolPage = "menu"
                                                        })
                                                    }
                                                    if (canUndo && enabled) {
                                                        DropdownMenuItem(
                                                            text = { Text("Undo") },
                                                            onClick = {
                                                                connectionMenu = false
                                                                onUndo()
                                                            },
                                                        )
                                                    }
                                                    // Connection — the session itself, apart from what it shows (RVW-CC).
                                                    if (toolsAvailable || (canUndo && enabled)) HorizontalDivider()
                                                    DropdownMenuItem(text = { Text("Reconnect") }, onClick = {
                                                        connectionMenu = false
                                                        onReconnect()
                                                    })
                                                    DropdownMenuItem(text = { Text("Disconnect") }, onClick = {
                                                        connectionMenu = false
                                                        onDisconnect()
                                                        onDismiss()
                                                    })
                                                    // Picture — what the session shows and captures.
                                                    HorizontalDivider()
                                                    DropdownMenuItem(text = { Text("Full screen") }, onClick = {
                                                        connectionMenu = false
                                                        immersive = true
                                                    })
                                                    DropdownMenuItem(
                                                        text = { Text("Fit desktop") },
                                                        onClick = {
                                                            if (nativeVideo != null) nativeVideo.onFit() else fitRequest++
                                                            connectionMenu = false
                                                        },
                                                    )
                                                    DropdownMenuItem(
                                                        text = { Text(if (videoEnabled) "Turn video off" else "Turn video on") },
                                                        enabled = nativeVideo == null || (nativeVideo.connected && !nativeVideo.changing),
                                                        onClick = {
                                                            connectionMenu = false
                                                            changeVideo(!videoEnabled)
                                                        },
                                                    )
                                                    if (nativeVideo?.audioSupported == true) {
                                                        DropdownMenuItem(
                                                            text = {
                                                                Text(
                                                                    if (nativeVideo.audioEnabled) {
                                                                        "Mute computer audio"
                                                                    } else {
                                                                        "Play computer audio"
                                                                    },
                                                                )
                                                            },
                                                            enabled = nativeVideo.connected && videoEnabled,
                                                            onClick = {
                                                                connectionMenu = false
                                                                nativeVideo.onToggleAudio()
                                                            },
                                                        )
                                                    }
                                                    if (snapshot?.supported == true && enabled && virtualDisplayLab) {
                                                        // A host screen sized like this device: sharp text, nothing scaled down.
                                                        if (snapshot.virtualDisplay == null) {
                                                            DropdownMenuItem(text = { Text("Make a screen for this device") }, onClick = {
                                                                connectionMenu = false
                                                                onInvokeAction(virtualDisplayAction(displayTarget).scopedTo(snapshot))
                                                            })
                                                        } else {
                                                            DropdownMenuItem(text = { Text("Back to the computer’s screen") }, onClick = {
                                                                connectionMenu = false
                                                                onInvokeAction(virtualDisplayOffAction().scopedTo(snapshot))
                                                            })
                                                        }
                                                    }
                                                    val captureEnabled = screenshotUnavailableReason == null
                                                    DropdownMenuItem(
                                                        text = { Text("Save screenshot") },
                                                        enabled = captureEnabled,
                                                        modifier = Modifier.semantics {
                                                            screenshotUnavailableReason?.let { stateDescription = "Unavailable: $it" }
                                                        },
                                                        onClick = {
                                                            connectionMenu = false
                                                            onScreenshot(false)
                                                        },
                                                    )
                                                    DropdownMenuItem(
                                                        text = { Text("Copy screenshot") },
                                                        enabled = captureEnabled,
                                                        modifier = Modifier.semantics {
                                                            screenshotUnavailableReason?.let { stateDescription = "Unavailable: $it" }
                                                        },
                                                        onClick = {
                                                            connectionMenu = false
                                                            onScreenshot(true)
                                                        },
                                                    )
                                                    val sendImageReason = when {
                                                        !fileTransferEnabled ->
                                                            fileTransferUnavailableReason
                                                                ?: "File transfer is disabled."
                                                        !enabled -> controlsUnavailableReason
                                                        else -> null
                                                    }
                                                    DropdownMenuItem(
                                                        text = { Text("Send image…") },
                                                        enabled = sendImageReason == null,
                                                        modifier = Modifier.semantics {
                                                            sendImageReason?.let { stateDescription = "Unavailable: $it" }
                                                        },
                                                        onClick = {
                                                            connectionMenu = false
                                                            onSendImage()
                                                        },
                                                    )
                                                    // Pointer — raw input rides the stream, not the companion API.
                                                    if (literalInputEnabled) {
                                                        HorizontalDivider()
                                                        SunshinePointerMode.entries.forEach { mode ->
                                                            DropdownMenuItem(
                                                                text = { Text("${mode.name} mode") },
                                                                modifier = Modifier.semantics {
                                                                    selected = selectedPointerMode == mode
                                                                    contentDescription = "${mode.name} mode"
                                                                },
                                                                trailingIcon = {
                                                                    if (selectedPointerMode ==
                                                                        mode
                                                                    ) {
                                                                        Icon(
                                                                            com.lumina.ui.components.home.OmarchyHomeIcons.Check,
                                                                            null,
                                                                        )
                                                                    }
                                                                },
                                                                onClick = {
                                                                    pointerMode = mode
                                                                    nativeVideo?.onTouchModeChange?.invoke(
                                                                        mode == SunshinePointerMode.Touch,
                                                                    )
                                                                    connectionMenu = false
                                                                },
                                                            )
                                                        }
                                                    }
                                                    // Window state only — move destinations live in the window picker (RVW-CC).
                                                    if (snapshot != null && enabled) {
                                                        HorizontalDivider()
                                                        val focused = snapshot.windows.firstOrNull { it.focused }
                                                        listOf(
                                                            "semantic:fullscreen" to "Fullscreen window",
                                                            "semantic:floating" to if (focused?.floating ==
                                                                true
                                                            ) {
                                                                "Tile window"
                                                            } else {
                                                                "Float window"
                                                            },
                                                        ).forEach { (id, label) ->
                                                            DropdownMenuItem(
                                                                text = { Text(label) },
                                                                enabled =
                                                                companionQuickAction(snapshot, enabled, id) != null,
                                                                modifier = Modifier.semantics {
                                                                    if (companionQuickAction(snapshot, enabled, id) == null &&
                                                                        controlsUnavailableReason != null
                                                                    ) {
                                                                        stateDescription = "Unavailable: $controlsUnavailableReason"
                                                                    }
                                                                },
                                                                onClick = {
                                                                    connectionMenu = false
                                                                    companionQuickAction(snapshot, enabled, id)?.let(onInvokeAction)
                                                                },
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                if (!immersive) {
                                    HorizontalDivider(thickness = Dp.Hairline, color = scheme.outlineVariant.copy(alpha = 0.6f))
                                }
                                if (watchOnly ||
                                    errorMessage != null
                                ) {
                                    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            if (watchOnly) "View only" else errorMessage ?: "Desktop controls disconnected",
                                            Modifier.weight(1f),
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                        if (errorMessage != null) OmarchyTextButton(onClick = onReconnect) { Text("Reconnect") }
                                    }
                                }
                                // A wall of "Unknown" helps no one: the diagnostic grid is for developer mode.
                                // Everyday states (not paired, video off) are explained in the picture itself.
                                diagnosticReport?.takeIf { diagnosticsAdvanced }?.let { report ->
                                    SessionDiagnosticsPanel(
                                        report = report,
                                        advanced = diagnosticsAdvanced,
                                        onRetry = onDiagnosticRetry,
                                        onReconnect = onDiagnosticReconnect,
                                        audioHealth = sunshineState.audioHealth,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                    )
                                }
                                if (snapshot?.supported == true || (videoOnly && snapshot != null) || nativeVideo != null) {
                                    Row(
                                        Modifier.weight(1f).fillMaxWidth().onGloballyPositioned { coordinates ->
                                            with(density) {
                                                videoAreaTop = coordinates.positionInParent().y.toDp()
                                                videoAreaHeight = coordinates.size.height.toDp()
                                            }
                                        },
                                    ) {
                                        Spacer(Modifier.width(docking.reservedWidth).fillMaxHeight())
                                        key("live-remote") {
                                            CompanionLiveRemote(
                                                remoteSnapshot, enabled, onInvokeAction,
                                                sunshineController.takeIf {
                                                    nativeVideo == null
                                                },
                                                sunshineState,
                                                videoEnabled,
                                                literalInputEnabled,
                                                sessionInputAvailable,
                                                onSessionInput,
                                                textSubmissions = textSubmissions,
                                                onSubmitText = onSubmitText,
                                                onRetryText = onRetryText,
                                                onDismissText = onDismissText,
                                                onSendToCurrentText = onSendToCurrentText,
                                                inputInterruption = inputInterruption,
                                                onDismissInputInterruption = onDismissInputInterruption,
                                                textSubmitAvailable = textSubmitAvailable,
                                                paired = sunshineIdentityAvailable,
                                                pairing = sunshinePairing,
                                                pairingPin = sunshinePairingPin,
                                                host = sunshineHost,
                                                error = sunshineError,
                                                videoSurface = videoSurface,
                                                nativeVideo = nativeVideo,
                                                onEnableVideo = { changeVideo(true) },
                                                onRetry = {
                                                    if (videoOnly || sunshineIdentityAvailable) onStartSunshine() else onProbeSunshine()
                                                },
                                                videoStalled = videoStalled,
                                                // The stall card's recovery is path-honest: a
                                                // companion/Sunshine session restarts only its
                                                // stream; the native video path has no lighter
                                                // restart than a full reconnect, and the card
                                                // labels it as one.
                                                onRetryVideo = if (nativeVideo != null) {
                                                    onReconnect
                                                } else if (fullScreen || videoOnly) {
                                                    {
                                                        if (videoOnly || sunshineIdentityAvailable) onStartSunshine() else onProbeSunshine()
                                                    }
                                                } else {
                                                    onReconnect
                                                },
                                                retryVideoReconnectsSession = nativeVideo != null || !(fullScreen || videoOnly),
                                                onPair = onBeginSunshinePairing, onCancelPair = onCancelSunshinePairing,
                                                mode = pointerMode, fitRequest = fitRequest,
                                                unavailableReason = controlsUnavailableReason.takeUnless { videoOnly },
                                                onOverview = ::openWindows,
                                                hideWindowStrip = showSidebar || pinnedWindows || videoOnly,
                                                videoOnly = videoOnly,
                                                onTools = { toolPage = "deck" },
                                                immersive = immersive,
                                                onExitImmersive = { immersive = false },
                                                interactionsBlocked = toolPage != null || windowChanging,
                                                modalToolsOpen = toolPage != null,
                                                modifier = Modifier.weight(1f).fillMaxHeight(),
                                            )
                                        }
                                    }
                                } else {
                                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                        Column(
                                            Modifier.padding(24.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(12.dp),
                                        ) {
                                            if (loading) CircularProgressIndicator(Modifier.size(24.dp))
                                            Text(
                                                errorMessage ?: snapshot?.message ?: "Connecting to your computer…",
                                                style = MaterialTheme.typography.bodyMedium,
                                            )
                                            if (!loading) OmarchyTextButton(onClick = onReconnect) { Text("Reconnect") }
                                        }
                                    }
                                }
                            }
                            // One panel stays mounted while its docking fraction reserves actual video width.
                            val panelMotion = if (reduceMotion) 0 else 180
                            // Retain Windows through its exit motion, then remove it.
                            // Modal tools own interaction while the sidebar is hidden.
                            if ((pinnedWindows || dockingFraction > 0f || toolPage == null) &&
                                (
                                    pinnedWindows ||
                                        dockingFraction > 0f ||
                                        showSidebar ||
                                        sidebarVisibility.currentState ||
                                        sidebarVisibility.targetState
                                    )
                            ) {
                                NativeVideoOverlay(Alignment.TopStart) {
                                    AnimatedVisibility(
                                        visibleState = sidebarVisibility,
                                        enter = slideInHorizontally(tween(panelMotion)) { -it / 8 } + fadeIn(tween(panelMotion)),
                                        exit = slideOutHorizontally(tween(if (panelMotion == 0) 0 else 120)) { -it / 8 } +
                                            fadeOut(tween(if (panelMotion == 0) 0 else 120)),
                                    ) {
                                        snapshot?.let { current ->
                                            CompanionWindowPicker(
                                                current,
                                                enabled,
                                                onInvokeAction,
                                                compact = true,
                                                pinned = pinnedWindows,
                                                state = windowPickerState,
                                                selection = selection,
                                                onClose = {
                                                    sidebarShown = false
                                                    onWindowsPinnedChange(false)
                                                },
                                                onPinToggle = {
                                                    if (pinnedWindows) {
                                                        onWindowsPinnedChange(false)
                                                        sidebarShown = true
                                                        toolPage = null
                                                    } else {
                                                        pinWindows()
                                                    }
                                                },
                                                onArrange = { toolPage = "arrange" },
                                                modifier = Modifier.offset(docking.left, docking.top)
                                                    .width(docking.width).height(docking.height)
                                                    .semantics {
                                                        contentDescription = if (pinnedWindows) {
                                                            "Pinned Windows panel"
                                                        } else {
                                                            "Floating Windows panel"
                                                        }
                                                    },
                                            )
                                        }
                                    }
                                }
                            }
                            actionStatus?.takeIf { status ->
                                toolPage == null &&
                                    status.isNotBlank() &&
                                    !status.startsWith("Focused ") &&
                                    !status.startsWith("Switched to ") &&
                                    !status.startsWith("Workspace ")
                            }?.let { status ->
                                NativeVideoOverlay(Alignment.TopCenter) {
                                    Text(
                                        status,
                                        modifier = Modifier.padding(top = if (immersive) 12.dp else 64.dp)
                                            .background(scheme.surfaceContainerHigh).padding(horizontal = 16.dp, vertical = 8.dp)
                                            .semantics { liveRegion = LiveRegionMode.Polite },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (status.contains("failed", ignoreCase = true)) scheme.error else scheme.onSurfaceVariant,
                                    )
                                }
                            }
                            // Tools cover the remote while its video surface stays mounted.
                            if (toolPage in setOf("menu", "deck") && snapshot != null) {
                                FineControlToolPanel(toolWidth, toolHeight, onDismiss = { toolPage = null }) {
                                    Column(
                                        Modifier.fillMaxWidth().heightIn(
                                            max = (toolHeight - 48.dp).coerceAtLeast(0.dp).coerceAtMost(600.dp),
                                        ),
                                    ) {
                                        Row(
                                            Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            OmarchyTextButton(onClick = { toolPage = "menu" }, modifier = Modifier.weight(1f)) {
                                                Text("Apps & commands", color = if (toolPage == "menu") accent else fg)
                                            }
                                            OmarchyTextButton(onClick = { toolPage = "deck" }, modifier = Modifier.weight(1f)) {
                                                Text("Computer controls", color = if (toolPage == "deck") accent else fg)
                                            }
                                        }
                                        if (errorMessage != null) {
                                            Column(
                                                Modifier.fillMaxWidth().background(scheme.errorContainer)
                                                    .padding(horizontal = 16.dp, vertical = 8.dp)
                                                    .semantics { liveRegion = LiveRegionMode.Polite },
                                            ) {
                                                Text(
                                                    errorMessage,
                                                    color = scheme.onErrorContainer,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                )
                                                OmarchyTextButton(onClick = onRefresh, enabled = !loading) {
                                                    Text("Refresh controls", color = scheme.onErrorContainer)
                                                }
                                            }
                                        }
                                        HorizontalDivider(color = scheme.outlineVariant)
                                        if (toolPage == "deck" && nativeVideo != null) {
                                            OmarchyTextButton(
                                                onClick = { toolPage = "performance" },
                                                enabled = enabled && snapshot.streamPerformance != null,
                                                modifier = Modifier.fillMaxWidth(),
                                            ) { Text("Performance comparison") }
                                            if (snapshot.streamPerformance == null) {
                                                Text(
                                                    "Performance comparison requires an updated native host.",
                                                    Modifier.padding(horizontal = 16.dp),
                                                    style = MaterialTheme.typography.bodySmall,
                                                )
                                            }
                                        }
                                        Box(Modifier.weight(1f, fill = false).fillMaxWidth()) {
                                            if (toolPage == "menu") {
                                                pages.SaveableStateProvider("menu") {
                                                    CompanionMenu(
                                                        snapshot.menu, enabled, fg, accent, onInvokeAction,
                                                        favorites, onToggleFavorite, operation = snapshot.operation,
                                                        loading = snapshot.menuLoading,
                                                        onDismiss = { toolPage = null },
                                                    )
                                                }
                                            } else {
                                                Column(
                                                    Modifier.fillMaxWidth().verticalScroll(
                                                        rememberScrollState(),
                                                    ).padding(horizontal = 16.dp),
                                                ) {
                                                    pages.SaveableStateProvider("deck") {
                                                        CompanionActionDeck(
                                                            snapshot, favorites, enabled, onInvokeAction, onToggleFavorite, onMoveFavorite,
                                                            layout = deckLayout, onLayoutChange = onDeckLayoutChange,
                                                            compactHeight = toolHeight * .8f - 64.dp, onDismiss = { toolPage = null },
                                                            unavailableReason = companionControlsUnavailableReason(
                                                                snapshot,
                                                                watchOnly,
                                                                errorMessage,
                                                            ),
                                                            onRetry = if (errorMessage != null && !watchOnly) onRefresh else null,
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            if (toolPage == "overview" && snapshot != null) {
                                FineControlToolPanel(toolWidth, toolHeight, onDismiss = { toolPage = null }) {
                                    pages.SaveableStateProvider("windows") {
                                        CompanionWindowPicker(
                                            snapshot,
                                            enabled,
                                            onInvokeAction,
                                            state = windowPickerState,
                                            selection = selection,
                                            onClose = { toolPage = null },
                                            onFocused = { toolPage = null },
                                            onArrange = { toolPage = "arrange" },
                                            onPinToggle = ::pinWindows,
                                        )
                                    }
                                }
                            }
                            if (toolPage == "performance") {
                                StreamPerformanceComparisonDialog(
                                    performanceComparison,
                                    snapshot?.streamPerformance?.modes.orEmpty(),
                                    onStartPerformanceComparison,
                                    onCancelPerformanceComparison,
                                    onApplyPerformanceMode,
                                    onDismiss = { toolPage = null },
                                )
                            }
                            if (toolPage == "arrange" && snapshot != null) {
                                FineControlToolPanel(toolWidth, toolHeight, onDismiss = { toolPage = null }) {
                                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                            Text("Arrange windows", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                                            OmarchyTextButton(onClick = { toolPage = "overview" }) { Text("Back") }
                                        }
                                        CompanionWindowOverview(snapshot, enabled, onInvokeAction)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun companionControlsUnavailableReason(snapshot: DesktopCompanionSnapshot?, watchOnly: Boolean, errorMessage: String?): String? =
    when {
        watchOnly -> "View-only mode. Desktop actions are disabled."
        errorMessage != null -> "Couldn’t update desktop controls. Try again."
        snapshot == null -> "Connecting to your computer…"
        !snapshot.supported -> "Desktop controls aren’t supported on this computer."
        else -> null
    }

/** What a person can do in the session deck, split by how the control reaches the computer. */
internal data class SessionControlCapabilities(
    /** Raw keyboard/pointer input over the live connection. Never a video setting. */
    val literalInputEnabled: Boolean,
    /** Companion-API actions: window focus, workspaces, shortcuts. Needs snapshot.supported. */
    val semanticActionsEnabled: Boolean,
)

/**
 * The deck's split capability gate (RVW-A). The old single `enabled` conflated three
 * capabilities, so a Sunshine-only session (snapshot.supported = false) could show
 * video but never type or click.
 *
 * Literal input rides whichever connection is live: the Sunshine stream when it
 * is streaming, or the session's own authenticated connection otherwise
 * ([sessionConnectionAvailable] — a companion session keeps typing and clicking
 * with the video fully stopped). A paired Sunshine identity is not an input
 * route until its stream is live. A Sunshine-only session has no session
 * connection to fall back on, so its input requires its own stream. The
 * remote's gate still checks which route is live when a batch is delivered.
 *
 * Semantic actions need the desktop companion API (snapshot.supported) and keep
 * the former `enabled` semantics exactly.
 */
internal fun sessionControlCapabilities(
    snapshot: DesktopCompanionSnapshot?,
    watchOnly: Boolean,
    errorMessage: String?,
    sunshineControllerAvailable: Boolean,
    sunshineStreamLive: Boolean,
    /** The session's authenticated connection can carry literal input with the stream stopped. */
    sessionConnectionAvailable: Boolean = false,
): SessionControlCapabilities {
    val semanticActionsEnabled = snapshot?.supported == true && !watchOnly && errorMessage == null
    val sunshineInputPathReady = sunshineControllerAvailable && sunshineStreamLive
    val literalInputEnabled = !watchOnly &&
        errorMessage == null &&
        (sunshineInputPathReady || sessionConnectionAvailable)
    return SessionControlCapabilities(
        literalInputEnabled = literalInputEnabled,
        semanticActionsEnabled = semanticActionsEnabled,
    )
}

/**
 * Header sub-state (RVW-BB): the header says exactly what connection state the
 * session has, never more. A Sunshine-only session IS its stream — before it
 * starts there is nothing connected, and the copy says so. A companion session's
 * desktop controls ride the session connection, so they stay connected when the
 * video is off or fails.
 */
internal fun sunshineDeckSubstate(
    videoOnly: Boolean,
    companionControls: Boolean,
    videoEnabled: Boolean,
    identityAvailable: Boolean,
    phase: SunshineStreamPhase,
    error: String?,
    videoStalled: Boolean = false,
): String? = when {
    // A live stall needs feedback even though the transport is still connected.
    phase == SunshineStreamPhase.STREAMING && videoStalled ->
        "Video interrupted"
    phase == SunshineStreamPhase.STREAMING -> null
    companionControls && !videoEnabled -> "Video off"
    companionControls && (error != null || phase == SunshineStreamPhase.FAILED) ->
        "Video unavailable"
    !videoOnly -> null
    !videoEnabled -> "Stream stopped"
    error != null || phase == SunshineStreamPhase.FAILED -> "Connection interrupted"
    !identityAvailable -> "Pairing required to continue"
    else -> "Ready to connect"
}

@Composable
internal fun CompanionSection(title: String, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
        trailing()
    }
}

/**
 * The session's single appearance decision (RVW-U + N10): the host's theme
 * colors when match-host is on and the snapshot carries a readable theme, else
 * the viewer's own [localScheme] untouched — never a hardcoded palette. The
 * deck, the companion system bars and the FineControlStyle consumers all
 * receive this resolved scheme; none re-decides.
 */
internal fun resolveSessionAppearance(
    hostTheme: DesktopCompanionTheme?,
    matchHostTheme: Boolean,
    localScheme: androidx.compose.material3.ColorScheme,
): androidx.compose.material3.ColorScheme = hostTheme
    ?.takeIf { matchHostTheme }
    ?.let { com.lumina.ui.theme.hostOmarchyTheme(it.name, it.background, it.foreground, it.accent)?.colorScheme() }
    ?: localScheme

/**
 * The single host-theme decision (RVW-U): the session resolves the snapshot's theme
 * against the match-host preference once, and every surface — deck, system bars,
 * host-themed chrome — consumes the result. No surface re-decides.
 */
internal fun resolveHostTheme(snapshotTheme: DesktopCompanionTheme?, matchHostTheme: Boolean): DesktopCompanionTheme? =
    snapshotTheme?.takeIf { matchHostTheme }

/** Narrow headers collapse the workspace strip into one chip (RVW-R); wide ones keep the strip. */
internal fun compactSessionHeader(width: androidx.compose.ui.unit.Dp): Boolean = width < 600.dp

/** Returns the destination workspace after a committed horizontal swipe. */
internal fun companionWorkspaceTargetIndex(activeIndex: Int?, dragDistance: Float, workspaceCount: Int, thresholdPx: Float = 48f): Int? {
    if (activeIndex == null || workspaceCount == 0 || kotlin.math.abs(dragDistance) < thresholdPx) return null
    val active = activeIndex.coerceIn(0, workspaceCount - 1)
    return (active + if (dragDistance < 0f) 1 else -1).coerceIn(0, workspaceCount - 1)
}
