package com.lumina.ui.components.session

import com.lumina.ui.theme.LuminaIconSize
import com.lumina.ui.theme.LuminaCorners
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
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.CompanionDeckLayout
import com.lumina.domain.model.CompanionFavorite
import com.lumina.domain.model.SessionDiagnosticReport
import com.lumina.engine.protocol.*
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.engine.sunshine.SunshineStreamController
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.engine.sunshine.SunshineStreamState
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.platform.NativeVideoOverlay
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.platform.reducedMotionRequested
import com.lumina.ui.res.*
import com.lumina.ui.text.UiText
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
    onLoadIcons: CompanionIconLoader? = null,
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
    onSubmitText: (target: String, text: String, onDecided: (UiText?) -> Unit) -> Unit = { _, _, _ -> },
    onRetryText: (target: String, opId: String, onDecided: (UiText?) -> Unit) -> Unit = { _, _, _ -> },
    onDismissText: (target: String, opId: String) -> Unit = { _, _ -> },
    /** The explicit unbound opt-in for a companion-bound record: send its text to whatever is focused NOW. */
    onSendToCurrentText: (target: String, opId: String, onDecided: (UiText?) -> Unit) -> Unit = { _, _, _ -> },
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
    onSendFile: (() -> Unit)? = null,
    onBrowseRemoteFiles: (() -> Unit)? = null,
    onShowFileTransfers: (() -> Unit)? = null,
    fileTransferCount: Int = 0,
    fileTransferEnabled: Boolean = true,
    fileTransferSupported: Boolean = true,
    fileTransferUnavailableReason: String? = null,
    actionStatus: String? = null,
    actionFailed: Boolean = false,
    onDismissActionStatus: (() -> Unit)? = null,
    actionDismissesMenu: Boolean = false,
    /** [actionStatus] confirms a focus or workspace switch the picture already shows. */
    actionIsNavigation: Boolean = false,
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
    sunshineSurface: (@Composable (Modifier, SunshineViewportTransform, androidx.compose.ui.unit.IntSize) -> Unit)? = null,
    nativeVideo: NativeDeckVideo? = null,
    /** Explicit output selection, also available when the selected output was unplugged. */
    onChooseDisplay: (() -> Unit)? = null,
    /** The computer runs Sunshine without Lumina: show its stream, no desktop controls. */
    videoOnly: Boolean = false,
    /** Experimental config-file flags (RVW-H/RVW-I): virtual-output actions and the lock-screen password box. */
    virtualDisplayLab: Boolean = false,
    unlockLab: Boolean = false,
    /** Shared status surfaces stack beneath notifications without covering their input targets. */
    sessionStatusOverlay: (@Composable () -> Unit)? = null,
    /** Consent for host-notification banner popups; the quiet indicator and inbox show either way (RVW-W). */
    notificationBanners: Boolean = false,
    onNotificationBannersChange: (Boolean) -> Unit = {},
    /** Per-computer consent for reading notification CONTENT (N06); the count and indicator stay either way. */
    notificationContent: Boolean = false,
    onNotificationContentChange: (Boolean) -> Unit = {},
    onOpenSettings: () -> Unit = {},
    performanceGraphsVisible: Boolean = false,
    onPerformanceGraphsChange: ((Boolean) -> Unit)? = null,
    performanceOverlay: (@Composable (Modifier) -> Unit)? = null,
    windowsPinned: Boolean = false,
    onWindowsPinnedChange: (Boolean) -> Unit = {},
    onWindowsDockingTransitionChange: (Boolean) -> Unit = {},
    reduceMotion: Boolean = reducedMotionRequested(),
) {
    val l10nAScreenshotIsAlready = stringResource(Res.string.session_a_screenshot_is_already_being_captured)
    val l10nVideoIsTurnedOff = stringResource(Res.string.session_video_is_turned_off)
    val l10nLiveVideoIsNot = stringResource(Res.string.companion_video_not_streaming)
    val l10nLiveVideoIsUnavailable = stringResource(Res.string.session_live_video_is_unavailable)
    val l10nConnectingToYourComputer = stringResource(Res.string.sui_connecting_to_your_computer)
    val l10nViewOnly = stringResource(Res.string.common_view_only)
    val l10nPinnedWindowsPanel = stringResource(Res.string.session_pinned_windows_panel)
    val l10nFloatingWindowsPanel = stringResource(Res.string.session_floating_windows_panel)
    if (!visible) return
    val videoEnabled = nativeVideo?.enabled ?: sunshineVideoEnabled
    val changeVideo = nativeVideo?.onEnabledChange ?: onSunshineVideoEnabledChange
    val remoteSnapshot = snapshot ?: DesktopCompanionSnapshot(schema = 1, supported = false, videoEnabled = videoEnabled)
    CompanionSnapshotPolling(
        videoOnly = videoOnly,
        fullScreen = fullScreen,
        sunshineIdentityAvailable = sunshineIdentityAvailable,
        nativeVideo = nativeVideo != null,
        sunshineVideoEnabled = sunshineVideoEnabled,
        onRefresh = onRefresh,
        onProbeSunshine = onProbeSunshine,
    )
    val pointerModeState = rememberSaveable {
        mutableStateOf(if (prefersOnScreenKeyboard) SunshinePointerMode.Trackpad else SunshinePointerMode.Touch)
    }
    val pointerMode by pointerModeState
    val selectedPointerMode = nativeVideo?.let {
        if (it.touchMode) SunshinePointerMode.Touch else SunshinePointerMode.Trackpad
    } ?: pointerMode
    val fitRequestState = remember { mutableIntStateOf(0) }
    val fitRequest by fitRequestState
    val toolPageState = rememberSaveable { mutableStateOf<String?>(null) }
    var toolPage by toolPageState
    // Observe the action result, not the open page: reopening the menu must
    // not replay the dismissal from an earlier accepted launch.
    LaunchedEffect(actionDismissesMenu) {
        if (actionDismissesMenu && toolPage in setOf("menu", "deck")) toolPage = null
    }
    fun openToolSection(page: String) {
        toolPage = page
    }
    var sidebarShown by rememberSaveable { mutableStateOf(false) }
    val sidebarVisibility = remember { MutableTransitionState(false) }
    // Picker state keys on the stable computer id + generation, never the
    // display name (N11): a rename keeps the search and pending selection.
    val windowPickerState = remember(hostId, snapshot?.generation) { WindowPickerState() }
    val selectionScope = rememberCoroutineScope()
    val selection = remember(selectionScope, hostId, snapshot?.generation) { SessionSelectionCoordinator(selectionScope) }
    val immersiveState = rememberSaveable { mutableStateOf(false) }
    var immersive by immersiveState
    // A picture-in-picture window shows only the desktop.
    val pictureInPicture = com.lumina.ui.platform.PictureInPicture.active
    val paletteOpenState = remember { mutableStateOf(false) }
    var paletteOpen by paletteOpenState
    val notificationsOpenState = remember { mutableStateOf(false) }
    val notificationsOpen by notificationsOpenState
    val keyboardRequestState = remember { mutableStateOf(0) }
    val keyboardRequest by keyboardRequestState
    // Reflect every held modifier without changing the remote input dispatch.
    var heldModifiers by remember { mutableStateOf<Set<RemoteModifier>>(emptySet()) }
    val windowFocused = androidx.compose.ui.platform.LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(windowFocused) { if (!windowFocused) heldModifiers = emptySet() }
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
    LaunchedEffect(capabilities.literalInputEnabled) {
        if (!capabilities.literalInputEnabled) heldModifiers = emptySet()
    }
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
    val keyboardLabel = stringResource(Res.string.on_screen_keyboard)
    val keyboardUnavailableReason = if (literalGate.enabled) null else streamKeyboardStateDescription(literalGate)
    // One dispatcher for every literal sender here: palette chords and the
    // lock-screen password — each batch whole, straight to the session entry.
    val sendLiteral: (List<SunshineInputEvent>) -> Unit = onSessionInput
    val controlsUnavailableReason = companionControlsUnavailableReason(snapshot, watchOnly, errorMessage)?.let { stringResource(it) }
    val screenshotUnavailableReason = when {
        screenshotBusy -> l10nAScreenshotIsAlready
        nativeVideo != null -> when {
            !nativeVideo.enabled -> l10nVideoIsTurnedOff
            !nativeVideo.live -> l10nLiveVideoIsNot
            else -> null
        }
        sunshineController == null -> l10nLiveVideoIsUnavailable
        !sunshineVideoEnabled -> l10nVideoIsTurnedOff
        sunshineState.phase != com.lumina.engine.sunshine.SunshineStreamPhase.STREAMING -> l10nLiveVideoIsNot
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
                        // Phones get one Waybar-style row instead of a header plus a bottom stack.
                        // A phone on its side is still a phone: with ~390dp of height, the tablet dock
                        // (workspaces, window cycler, Windows and Keyboard) would cover most of the picture.
                        val shortTouchScreen = prefersOnScreenKeyboard && maxHeight < 500.dp
                        val phoneBar = (compactHeader || shortTouchScreen) &&
                            prefersOnScreenKeyboard &&
                            snapshot?.supported == true &&
                            !videoOnly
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
                        var statusOverlayHeight by remember { mutableStateOf(0.dp) }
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
                                heldModifiers = remoteModifiersForKeyEvent(event)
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
                            SessionDeckStatusLayer(
                                snapshot = snapshot,
                                hostName = hostName,
                                heldModifiers = heldModifiers,
                                notificationsOpen = notificationsOpen,
                                notificationBanners = notificationBanners,
                                onNotificationBannersChange = onNotificationBannersChange,
                                notificationContent = notificationContent,
                                onNotificationContentChange = onNotificationContentChange,
                                sessionStatusOverlay = sessionStatusOverlay,
                                literalGate = literalGate,
                                watchOnly = watchOnly,
                                unlockLab = unlockLab,
                                sendLiteral = sendLiteral,
                                onStatusOverlayHeight = { statusOverlayHeight = it },
                            )
                            Column(Modifier.fillMaxSize()) {
                                if (!immersive && !pictureInPicture) {
                                    SessionDeckHeader(
                                        snapshot = snapshot,
                                        enabled = enabled,
                                        phoneBar = phoneBar,
                                        compactHeader = compactHeader,
                                        hostName = hostName,
                                        nativeVideo = nativeVideo,
                                        videoOnly = videoOnly,
                                        sunshineVideoEnabled = sunshineVideoEnabled,
                                        sunshineIdentityAvailable = sunshineIdentityAvailable,
                                        sunshineState = sunshineState,
                                        sunshineError = sunshineError,
                                        videoStalled = videoStalled,
                                        loading = loading,
                                        toolPageState = toolPageState,
                                        immersiveState = immersiveState,
                                        paletteOpenState = paletteOpenState,
                                        notificationsOpenState = notificationsOpenState,
                                        openToolSection = ::openToolSection,
                                        goToWorkspace = ::goToWorkspace,
                                        openWindows = ::openWindows,
                                        onInvokeAction = onInvokeAction,
                                        onDisconnect = onDisconnect,
                                        onDismiss = onDismiss,
                                    ) {
                                        SessionDeckMoreMenu(
                                            snapshot = snapshot,
                                            enabled = enabled,
                                            phoneBar = phoneBar,
                                            compactHeader = compactHeader,
                                            immersiveState = immersiveState,
                                            paletteOpenState = paletteOpenState,
                                            notificationsOpenState = notificationsOpenState,
                                            keyboardRequestState = keyboardRequestState,
                                            fitRequestState = fitRequestState,
                                            pointerModeState = pointerModeState,
                                            selectedPointerMode = selectedPointerMode,
                                            keyboardLabel = keyboardLabel,
                                            literalGate = literalGate,
                                            keyboardUnavailableReason = keyboardUnavailableReason,
                                            literalInputEnabled = literalInputEnabled,
                                            nativeVideo = nativeVideo,
                                            onChooseDisplay = onChooseDisplay,
                                            videoEnabled = videoEnabled,
                                            changeVideo = changeVideo,
                                            virtualDisplayLab = virtualDisplayLab,
                                            displayTarget = displayTarget,
                                            performanceGraphsVisible = performanceGraphsVisible,
                                            onPerformanceGraphsChange = onPerformanceGraphsChange,
                                            screenshotUnavailableReason = screenshotUnavailableReason,
                                            onScreenshot = onScreenshot,
                                            onSendImage = onSendImage,
                                            onSendFile = onSendFile,
                                            onBrowseRemoteFiles = onBrowseRemoteFiles,
                                            onShowFileTransfers = onShowFileTransfers,
                                            fileTransferCount = fileTransferCount,
                                            fileTransferEnabled = fileTransferEnabled,
                                            fileTransferSupported = fileTransferSupported,
                                            fileTransferUnavailableReason = fileTransferUnavailableReason,
                                            canUndo = canUndo,
                                            onUndo = onUndo,
                                            onInvokeAction = onInvokeAction,
                                            onOpenSettings = onOpenSettings,
                                            onReconnect = onReconnect,
                                            onDisconnect = onDisconnect,
                                            onDismiss = onDismiss,
                                        )
                                    }
                                }
                                if (!immersive && !pictureInPicture) {
                                    HorizontalDivider(thickness = Dp.Hairline, color = scheme.outlineVariant.copy(alpha = 0.6f))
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
                                                sunshineSurface = sunshineSurface,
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
                                                onLeave = onDisconnect,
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
                                                onMenu = { openToolSection("menu") },
                                                phoneBar = phoneBar,
                                                keyboardRequest = keyboardRequest,
                                                phoneKeyboardEnabled = literalInputEnabled,
                                                watchOnly = watchOnly,
                                                immersive = immersive || pictureInPicture,
                                                pictureOnly = pictureInPicture,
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
                                            if (loading) com.lumina.ui.components.LuminaLoadingIndicator(size = 24.dp)
                                            Text(
                                                errorMessage ?: snapshot?.message ?: l10nConnectingToYourComputer,
                                                style = MaterialTheme.typography.bodyMedium,
                                            )
                                            if (!loading) {
                                                if (errorMessage != null) {
                                                    OmarchyTextButton(onClick = onRefresh) {
                                                        Text(stringResource(Res.string.ui_refresh_controls_24873c))
                                                    }
                                                } else {
                                                    OmarchyTextButton(onClick = onReconnect) {
                                                        Text(stringResource(Res.string.session_reconnect))
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            // Graphs share the actual remaining picture area. They never reserve video
                            // space, cover a pinned/floating Windows panel, or take priority over tools.
                            val graphTop = maxOf(videoAreaTop, if (statusOverlayHeight > 0.dp) 68.dp + statusOverlayHeight else 0.dp)
                            val graphHeight = (videoAreaTop + videoAreaHeight - graphTop).coerceAtLeast(0.dp)
                            if (performanceOverlay != null &&
                                graphHeight >= 56.dp &&
                                toolPage == null &&
                                !pictureInPicture &&
                                !paletteOpen &&
                                snapshot?.locked != true
                            ) {
                                NativeVideoOverlay(Alignment.TopStart) {
                                    performanceOverlay(
                                        Modifier.padding(
                                            start = maxOf(docking.reservedWidth, if (showSidebar) 312.dp else 0.dp),
                                            top = graphTop,
                                        ).fillMaxWidth().height(graphHeight),
                                    )
                                }
                            }
                            // Availability feedback overlays the picture; it never changes its size or input coordinates.
                            if (toolPage == null &&
                                (watchOnly || errorMessage != null) &&
                                (snapshot?.supported == true || (videoOnly && snapshot != null) || nativeVideo != null)
                            ) {
                                NativeVideoOverlay(Alignment.TopCenter) {
                                    Row(
                                        Modifier.padding(top = videoAreaTop + 8.dp, start = 12.dp, end = 12.dp)
                                            .widthIn(max = 560.dp)
                                            .background(
                                                scheme.surfaceContainerHigh,
                                                LuminaCorners.Pane,
                                            )
                                            .border(
                                                Dp.Hairline,
                                                scheme.outlineVariant,
                                                LuminaCorners.Pane,
                                            )
                                            .padding(horizontal = 12.dp, vertical = 6.dp)
                                            .semantics { liveRegion = LiveRegionMode.Polite },
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        // View only says what it is with the same eye as its switch in the menu.
                                        if (errorMessage == null) {
                                            Icon(
                                                com.lumina.ui.components.home.OmarchyHomeIcons.Eye,
                                                null,
                                                Modifier.size(LuminaIconSize.Small),
                                                tint = scheme.onSurfaceVariant,
                                            )
                                        }
                                        Text(
                                            errorMessage ?: l10nViewOnly,
                                            Modifier.weight(1f, fill = false),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (errorMessage != null) scheme.error else scheme.onSurfaceVariant,
                                            maxLines = 3,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (errorMessage != null) {
                                            OmarchyTextButton(onClick = onRefresh, enabled = !loading) {
                                                Text(stringResource(Res.string.ui_refresh_controls_24873c))
                                            }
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
                                                            l10nPinnedWindowsPanel
                                                        } else {
                                                            l10nFloatingWindowsPanel
                                                        }
                                                    },
                                            )
                                        }
                                    }
                                }
                            }
                            actionStatus?.takeIf { status ->
                                toolPage == null &&
                                    errorMessage == null &&
                                    !watchOnly &&
                                    status.isNotBlank() &&
                                    !actionIsNavigation
                            }?.let { status ->
                                NativeVideoOverlay(Alignment.TopCenter) {
                                    CompanionActionNotice(
                                        message = status,
                                        failed = actionFailed,
                                        onDismiss = onDismissActionStatus,
                                        modifier = Modifier.padding(top = if (immersive) 12.dp else 64.dp, start = 16.dp, end = 16.dp),
                                    )
                                }
                            }
                            SessionDeckToolPanels(
                                toolPageState = toolPageState,
                                snapshot = snapshot,
                                enabled = enabled,
                                toolWidth = toolWidth,
                                toolHeight = toolHeight,
                                compactHeader = compactHeader,
                                errorMessage = errorMessage,
                                loading = loading,
                                watchOnly = watchOnly,
                                actionStatus = actionStatus,
                                actionFailed = actionFailed,
                                onDismissActionStatus = onDismissActionStatus,
                                favorites = favorites,
                                deckLayout = deckLayout,
                                pages = pages,
                                windowPickerState = windowPickerState,
                                selection = selection,
                                openToolSection = ::openToolSection,
                                pinWindows = ::pinWindows,
                                onInvokeAction = onInvokeAction,
                                onRefresh = onRefresh,
                                onToggleFavorite = onToggleFavorite,
                                onMoveFavorite = onMoveFavorite,
                                onDeckLayoutChange = onDeckLayoutChange,
                                onLoadIcons = onLoadIcons,
                            )
                        }
                    }
                }
            }
        }
    }
}
