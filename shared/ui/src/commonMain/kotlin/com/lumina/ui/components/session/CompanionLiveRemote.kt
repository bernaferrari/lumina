package com.lumina.ui.components.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.engine.protocol.*
import com.lumina.engine.sunshine.*
import com.lumina.ui.components.OmarchyAlertDialog
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.platform.NativeVideoOverlay
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.platform.reducedMotionRequested
import com.lumina.ui.platform.sunshineHardwareInput
import com.lumina.ui.render.SunshineVideoSurface
import com.lumina.ui.res.*
import com.lumina.ui.viewmodel.session.DESKTOP_COMPOSER_TARGET
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/** One persistent video surface. Tools open above it without detaching the decoder. */
@Composable
internal fun CompanionLiveRemote(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    invoke: (DesktopCompanionAction) -> Unit,
    controller: SunshineStreamController?,
    stream: SunshineStreamState,
    videoWanted: Boolean,
    /** Raw keyboard/pointer input gate (RVW-A): the live Sunshine stream, or the session connection. */
    literalInputEnabled: Boolean,
    /** The session's authenticated connection can carry literal input with the video stopped (companion sessions). */
    sessionInputAvailable: Boolean = false,
    /**
     * THE literal input dispatch entry: every batch — hardware keys, gestures,
     * chords, key accessories — goes here and the session picks the transport
     * once per batch from live state. This callback never decides a route.
     */
    onSessionInput: (List<SunshineInputEvent>) -> Unit = {},
    /** Session-owned submitted-text records (N03), keyed by composer target. */
    textSubmissions: Map<String, List<com.lumina.ui.viewmodel.session.SessionTextSubmission>> = emptyMap(),
    onSubmitText: (target: String, text: String, onDecided: (String?) -> Unit) -> Unit = { _, _, _ -> },
    onRetryText: (target: String, opId: String, onDecided: (String?) -> Unit) -> Unit = { _, _, _ -> },
    onDismissText: (target: String, opId: String) -> Unit = { _, _ -> },
    /** The explicit unbound opt-in for a companion-bound record: send its text to whatever is focused NOW. */
    onSendToCurrentText: (target: String, opId: String, onDecided: (String?) -> Unit) -> Unit = { _, _, _ -> },
    /** ONE consolidated raw-input interruption line (null hides it); per-batch diagnostics live behind its Details. */
    inputInterruption: com.lumina.ui.viewmodel.session.LiteralInputInterruption? = null,
    onDismissInputInterruption: () -> Unit = {},
    /** True while the session accepts companion text submissions (route liveness). */
    textSubmitAvailable: Boolean = true,
    paired: Boolean,
    pairing: Boolean,
    pairingPin: String?,
    host: String?,
    error: String?,
    onRetry: () -> Unit,
    onPair: () -> Unit,
    onCancelPair: () -> Unit,
    mode: SunshinePointerMode,
    fitRequest: Int,
    unavailableReason: String? = null,
    onOverview: () -> Unit = {},
    modifier: Modifier = Modifier,
    hideWindowStrip: Boolean = false,
    interactionsBlocked: Boolean = false,
    modalToolsOpen: Boolean = false,
    immersive: Boolean = false,
    /** Picture-in-picture: the desktop alone, with no controls over it. */
    pictureOnly: Boolean = false,
    onExitImmersive: () -> Unit = {},
    videoSurface: (@Composable () -> Unit)? = null,
    nativeVideo: NativeDeckVideo? = null,
    onEnableVideo: () -> Unit = onRetry,
    /** Opens the host's Omarchy menu (Tools › Omarchy menu). */
    onMenu: (() -> Unit)? = null,
    /** The header is the phone Waybar: no bottom strip, carousel or dock. */
    phoneBar: Boolean = false,
    /** Bumped by the header's ⋯ menu to toggle the keyboard. */
    keyboardRequest: Int = 0,
    /** With [phoneBar]: a floating keyboard button sits at the bottom, under your thumb. */
    phoneKeyboardEnabled: Boolean = true,
    /** Sunshine alone: no desktop controls, so the copy speaks only about the stream. */
    videoOnly: Boolean = false,
    /** Live frame-stall side-channel: frames stopped while the connection stayed CONNECTED. */
    videoStalled: Boolean = false,
    /** Recovery for the stall card; null hides the affordance. */
    onRetryVideo: (() -> Unit)? = null,
    /** True when recovery requires a full session reconnect — the label must say so. */
    retryVideoReconnectsSession: Boolean = false,
) {
    val localizedRemoteDesktopVideo = stringResource(Res.string.ui_remote_desktop_video_3d41ec)
    val localizedWindows = stringResource(Res.string.ux_windows)
    val localizedHideWindowControls = stringResource(Res.string.ui_hide_window_controls_4a7782)
    val localizedKeyboard = stringResource(Res.string.ui_keyboard_6662c4)

    var controlsExpanded by rememberSaveable { mutableStateOf(true) }
    var transform by remember(controller) { mutableStateOf(SunshineViewportTransform()) }
    var viewport by remember { mutableStateOf(Size.Zero) }
    var keyboard by remember { mutableStateOf(false) }
    val keyboardTarget = snapshot.windows.firstOrNull { it.focused }?.address ?: DESKTOP_COMPOSER_TARGET
    val keyboardPanelState = remember(host, snapshot.generation, keyboardTarget) { StreamKeyboardPanelState() }
    // The phone as a laptop: a trackpad or the keyboard docks under the picture, one at a time.
    var trackpad by remember { mutableStateOf(false) }
    fun openKeyboard() {
        keyboardPanelState.closeComposer()
        trackpad = false
        keyboard = true
    }
    fun openTrackpad() {
        keyboardPanelState.closeComposer()
        keyboard = false
        trackpad = true
    }
    LaunchedEffect(keyboardRequest) {
        if (keyboardRequest > 0) {
            if (keyboard) keyboard = false else openKeyboard()
        }
    }
    fun hideKeyboardForPhysicalTyping() {
        if (keyboard && !prefersOnScreenKeyboard) {
            keyboardPanelState.closeComposer()
            keyboard = false
        }
    }
    val keyboardDrafts = remember(host, snapshot.generation) { mutableStateMapOf<String, String>() }
    val keyboardDraft = keyboardDrafts[keyboardTarget].orEmpty()
    var pairingDialog by remember { mutableStateOf(false) }
    LaunchedEffect(immersive) {
        controlsExpanded = !immersive
        keyboard = false
    }
    val colors = MaterialTheme.colorScheme
    val live = nativeVideo?.live ?: (controller != null && stream.phase == SunshineStreamPhase.STREAMING)
    // Enablement only, never routing: the gate turns the literal-input UI on
    // and off; every dispatched batch is routed by the session, once per batch
    // (RVW-A/DD: delivery needs the live Sunshine stream or the session's own
    // connection, whichever is alive when the batch is dispatched).
    val keyboardGate = streamKeyboardGate(
        sessionInputEnabled = literalInputEnabled && !interactionsBlocked,
        companionConnectionAvailable = sessionInputAvailable && !interactionsBlocked,
        controllerAvailable = controller != null,
        streamLive = live,
        unavailableReason = unavailableReason,
    )
    // One dispatcher for every literal sender here: hardware keys, gestures,
    // chords — each batch whole, straight to the session-owned entry.
    val sendLiteral: (List<SunshineInputEvent>) -> Unit = onSessionInput
    val inputEnabled = keyboardGate.enabled
    val keyboardStateDescription = streamKeyboardStateDescription(keyboardGate)
    val videoSize = Size(
        (nativeVideo?.width ?: stream.width).takeIf { it > 0 }?.toFloat() ?: 1280f,
        (nativeVideo?.height ?: stream.height).takeIf { it > 0 }?.toFloat() ?: 720f,
    )
    LaunchedEffect(fitRequest) { transform = SunshineViewportTransform() }
    LaunchedEffect(viewport, videoSize) {
        transform =
            transform.copy(pan = SunshineViewportMath.clampPan(viewport, videoSize, transform.zoom, transform.pan))
    }
    LaunchedEffect(paired) { if (paired) pairingDialog = false }
    LaunchedEffect(modalToolsOpen) {
        if (modalToolsOpen) {
            keyboard = false
            trackpad = false
        }
    }
    LaunchedEffect(keyboardGate.enabled, videoWanted) {
        if (!keyboardGate.enabled) {
            keyboard = false
        }
    }

    BoxWithConstraints(
        modifier.onPreviewKeyEvent { event ->
            if (keyboard && event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                keyboard = false
                true
            } else if (immersive && event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                onExitImmersive()
                true
            } else {
                false
            }
        }.fillMaxSize().then(if (keyboard) Modifier.imePadding() else Modifier),
    ) {
        val compactDock = maxWidth < 500.dp
        val motionDuration = if (reducedMotionRequested()) 0 else 180
        val floatingControls = !prefersOnScreenKeyboard
        // A live picture is letterboxed in the page color so it sits flush with
        // the header; placeholders keep the raised surface.
        // Windows you can pick up: rest a finger on one in the picture (CompanionWindowLift.kt).
        val liftState = remember { WindowLiftState() }
        val (onLiftHaptic, onTargetHaptic) = rememberLiftHaptics()
        val density = LocalDensity.current
        // The native picture's pinch camera is a side-channel: read it when a lift
        // asks, so pinching never recomposes this deck.
        val nativeTransform = nativeVideo?.viewportTransform
        val liveLiftFrame = {
            LiveWindowFrame(
                viewport,
                videoSize,
                nativeTransform?.value?.let { SunshineViewportTransform(it.zoom, Offset(it.panX, it.panY)) } ?: transform,
            )
        }
        val liftFrame = liveLiftFrame()
        val liftZones = with(density) { LiftZones.of(viewport, 40.dp.toPx(), 168.dp.toPx(), 48.dp.toPx(), 28.dp.toPx()) }
        val latestLift by rememberUpdatedState(Triple(snapshot, liveLiftFrame, liftZones))
        val latestEnabled by rememberUpdatedState(enabled)
        val liftAvailable = !pictureOnly &&
            prefersOnScreenKeyboard &&
            inputEnabled &&
            enabled &&
            !modalToolsOpen &&
            !interactionsBlocked &&
            snapshot.workspaceViewport != null
        val video: @Composable (Modifier) -> Unit = { videoModifier ->
            Box(
                videoModifier.windowLift(
                    state = liftState,
                    active = liftAvailable,
                    snapshot = { latestLift.first },
                    enabled = { latestEnabled },
                    frame = { latestLift.second() },
                    zones = { latestLift.third },
                    onLift = onLiftHaptic,
                    onTargetChange = onTargetHaptic,
                    onCommit = { invoke(it) },
                ).pointerInput(keyboard, keyboardPanelState.composing) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        if (keyboard && keyboardPanelState.composing) keyboardPanelState.closeComposer()
                    }
                }.onFocusChanged {
                    if (it.isFocused && keyboard && keyboardPanelState.composing) keyboardPanelState.closeComposer()
                }.sunshineHardwareInput(
                    // The native presenter owns input while showing video;
                    // the deck retains hardware typing when video is paused.
                    enabled = inputEnabled && (nativeVideo == null || !nativeVideo.enabled),
                    targetKey = Triple(controller, snapshot.generation, keyboardTarget),
                    onInput = {
                        if (it is SunshineInputEvent.Text || (it is SunshineInputEvent.Key && it.pressed)) {
                            hideKeyboardForPhysicalTyping()
                        }
                        sendLiteral(listOf(it))
                    },
                ).clip(RectangleShape)
                    .then(
                        if (nativeVideo == null && !immersive && (live || videoSurface != null)) {
                            Modifier.border(Dp.Hairline, colors.outlineVariant, RectangleShape)
                        } else {
                            Modifier
                        },
                    ).background(if (live) colors.background else colors.surfaceContainerLow)
                    .onSizeChanged { viewport = Size(it.width.toFloat(), it.height.toFloat()) }
                    .semantics {
                        contentDescription = localizedRemoteDesktopVideo
                        if (!inputEnabled) {
                            stateDescription = unavailableReason ?: when {
                                !videoWanted -> "Video is turned off."
                                !live -> "Live video is not streaming."
                                else -> "Desktop input is disabled."
                            }
                        }
                    }
                    .then(
                        if (inputEnabled && nativeVideo == null) {
                            Modifier.sunshineGestures(mode, viewport, videoSize, transform, {
                                transform = it
                            }, { gesture ->
                                if (gesture is SunshineGestureEvent.WorkspaceSwipe) {
                                    adjacentWorkspace(snapshot, gesture.direction)
                                        ?.let { companionWorkspaceTargetAction(snapshot, enabled, it) }
                                        ?.let { invoke(it.scopedTo(snapshot)) }
                                } else {
                                    gesture.toSunshineInput()?.let { sendLiteral(listOf(it)) }
                                }
                            })
                        } else {
                            Modifier
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                // Keep the video area visible through connecting and failure states.
                if (controller != null) {
                    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        val ratio = videoSize.width / videoSize.height
                        val width = minOf(maxWidth, maxHeight * ratio)
                        SunshineVideoSurface(
                            controller,
                            Modifier.size(width, width / ratio),
                            transform.zoom,
                            transform.pan.x,
                            transform.pan.y,
                            videoSize.width.toInt(),
                            videoSize.height.toInt(),
                        )
                    }
                }
                videoSurface?.invoke()
                nativeVideo?.surface?.invoke(::hideKeyboardForPhysicalTyping)
                WindowLiftOverlay(liftState, snapshot, liftFrame, liftZones)
                LiftHint(visible = liftAvailable && phoneBar, lifting = liftState.lifting)
                // Trackpad and keyboard float in the thumb's corner rather than taking a bar of their own.
                if (phoneBar && !keyboard && !trackpad && !modalToolsOpen && !liftState.lifting && !pictureOnly) {
                    Row(
                        Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        ThumbButton(
                            com.lumina.ui.components.home.OmarchyHomeIcons.Trackpad,
                            "Trackpad",
                            enabled = !interactionsBlocked,
                            onClick = ::openTrackpad,
                        )
                        ThumbButton(
                            com.lumina.ui.components.home.OmarchyHomeIcons.Keyboard,
                            "Keyboard",
                            enabled = phoneKeyboardEnabled && !interactionsBlocked,
                            onClick = ::openKeyboard,
                        )
                    }
                }
                if (nativeVideo != null && (!nativeVideo.enabled || !nativeVideo.connected || videoStalled)) {
                    Surface(color = colors.background, modifier = Modifier.fillMaxSize()) {
                        Column(
                            Modifier.fillMaxSize().padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                        ) {
                            Text(
                                when {
                                    !nativeVideo.connected -> "Connection interrupted"
                                    !nativeVideo.enabled -> "Video is turned off"
                                    else -> "Video interrupted"
                                },
                                style = MaterialTheme.typography.titleMedium,
                            )
                            if (nativeVideo.connected && !nativeVideo.enabled) {
                                Text(
                                    stringResource(Res.string.ui_keyboard_and_desktop_controls_remain_availabl_6968f5),
                                    textAlign = TextAlign.Center,
                                )
                                OmarchyButton(onClick = onEnableVideo, enabled = !nativeVideo.changing) {
                                    Text(if (nativeVideo.changing) "Updating video…" else "Turn video on")
                                }
                            } else {
                                OmarchyButton(onClick = onRetryVideo ?: onRetry) {
                                    Text(stringResource(Res.string.session_diagnostic_reconnect))
                                }
                            }
                        }
                    }
                }
                if (nativeVideo == null && videoSurface == null && (!live || videoStalled)) {
                    Surface(color = colors.background.copy(alpha = .94f), modifier = Modifier.fillMaxSize()) {
                        Column(
                            Modifier.fillMaxSize().padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                        ) {
                            val failure = error ?: stream.error
                            when {
                                videoStalled -> {
                                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.WifiOff, null, Modifier.size(28.dp))
                                    Text(
                                        stringResource(Res.string.ui_video_interrupted_7a669f),
                                        style = MaterialTheme.typography.titleMedium,
                                        textAlign = TextAlign.Center,
                                    )
                                    Text(
                                        if (retryVideoReconnectsSession) {
                                            "The picture stopped updating. Controls still work; this reconnects the whole session."
                                        } else {
                                            "The picture stopped updating, but every control still works."
                                        },
                                        modifier = Modifier.widthIn(max = 300.dp),
                                        style = MaterialTheme.typography.bodyMedium,
                                        textAlign = TextAlign.Center,
                                        color = colors.onSurfaceVariant,
                                    )
                                    onRetryVideo?.let { retry ->
                                        OmarchyTextButton(onClick = retry) {
                                            Text(if (retryVideoReconnectsSession) "Reconnect" else "Retry video")
                                        }
                                    }
                                }
                                !videoWanted -> {
                                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Monitor, null, Modifier.size(28.dp))
                                    Text(stringResource(Res.string.ui_video_is_off_78d58e), style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        videoOffEmptyStateBody(snapshot.supported),
                                        style = MaterialTheme.typography.bodySmall,
                                        textAlign = TextAlign.Center,
                                    )
                                    OmarchyTextButton(onClick = onEnableVideo) { Text(stringResource(Res.string.ui_turn_on_video_ccdbfc)) }
                                }
                                pairing -> {
                                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                                    Text(stringResource(Res.string.ui_waiting_for_pairing_ddef1c))
                                }
                                failure != null || stream.phase == SunshineStreamPhase.FAILED -> {
                                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.WifiOff, null, Modifier.size(28.dp))
                                    Text(
                                        if (videoOnly) "Screen connection unavailable" else "Video interrupted",
                                        style = MaterialTheme.typography.titleMedium,
                                        textAlign = TextAlign.Center,
                                    )
                                    Text(
                                        failure ?: "The stream stopped.",
                                        modifier = Modifier.widthIn(max = 300.dp),
                                        style = MaterialTheme.typography.bodyMedium,
                                        textAlign = TextAlign.Center,
                                        color = colors.onSurfaceVariant,
                                    )
                                    OmarchyTextButton(onClick = onRetry) { Text(stringResource(Res.string.ui_retry_connection_eccee4)) }
                                    if (!paired && failure?.contains("pair", ignoreCase = true) == true) {
                                        OmarchyButton(onClick = {
                                            pairingDialog = true
                                        }) { Text(stringResource(Res.string.ux_screen_setup)) }
                                    }
                                }
                                // Not paired yet is a step to take, not a failure.
                                !paired -> {
                                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.ScreenShare, null, Modifier.size(28.dp))
                                    Text(
                                        if (videoOnly) "Pair with Sunshine" else stringResource(Res.string.ux_screen_setup),
                                        style = MaterialTheme.typography.titleMedium,
                                    )
                                    Text(
                                        if (videoOnly) {
                                            "Once, so this device can see and control the screen."
                                        } else {
                                            stringResource(
                                                Res.string.ux_screen_setup_body,
                                            )
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        textAlign = TextAlign.Center,
                                    )
                                    OmarchyButton(onClick = { pairingDialog = true }) { Text(stringResource(Res.string.ux_screen_setup)) }
                                }
                                else -> {
                                    CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                                    Text(stringResource(Res.string.ui_connecting_video_96cddc), style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                }
                if (!phoneBar && !controlsExpanded && !keyboard && !modalToolsOpen) {
                    Surface(
                        onClick = ::openKeyboard,
                        enabled = keyboardGate.enabled,
                        shape = RoundedCornerShape(8.dp),
                        color = colors.surface.copy(alpha = .94f),
                        border = BorderStroke(1.dp, colors.outlineVariant),
                        modifier = Modifier.align(Alignment.BottomStart).padding(12.dp).size(48.dp).semantics {
                            if (!keyboardGate.enabled) stateDescription = keyboardStateDescription
                        },
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Keyboard, localizedKeyboard, Modifier.size(22.dp))
                        }
                    }
                    // Controls open OVER the picture (RVW-T): immersive survives them,
                    // and leaving full screen stays its own explicit action.
                    Row(
                        Modifier.align(Alignment.BottomEnd).padding(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Surface(
                            onClick = { controlsExpanded = true },
                            shape = RoundedCornerShape(8.dp),
                            color = colors.surface.copy(alpha = .94f),
                            border = BorderStroke(1.dp, colors.outlineVariant),
                            modifier = Modifier.size(48.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    com.lumina.ui.components.home.OmarchyHomeIcons.ChevronUp,
                                    "Show window controls",
                                    Modifier.size(22.dp),
                                )
                            }
                        }
                        if (immersive) {
                            Surface(
                                onClick = onExitImmersive,
                                shape = RoundedCornerShape(8.dp),
                                color = colors.surface.copy(alpha = .94f),
                                border = BorderStroke(1.dp, colors.outlineVariant),
                                modifier = Modifier.size(48.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        com.lumina.ui.components.home.OmarchyHomeIcons.FullscreenExit,
                                        "Exit full screen",
                                        Modifier.size(22.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        val dock: @Composable (Modifier) -> Unit = { dockModifier ->
            Column(
                // Floating over the picture, the dock is one framed strip; a backing
                // panel around it would read as a second frame.
                dockModifier.widthIn(max = 550.dp)
                    .then(if (floatingControls) Modifier else Modifier.background(colors.surface.copy(alpha = .96f))),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                AnimatedVisibility(
                    visible = !phoneBar && prefersOnScreenKeyboard && controlsExpanded && !keyboard && !hideWindowStrip,
                    enter = slideInVertically(tween(motionDuration)) { it / 4 } + fadeIn(tween(motionDuration)),
                    exit =
                    slideOutVertically(tween(if (motionDuration == 0) 0 else 120)) { it / 4 } +
                        fadeOut(tween(if (motionDuration == 0) 0 else 120)),
                ) {
                    Column(Modifier.widthIn(max = 550.dp).fillMaxWidth()) {
                        // Workspaces within thumb reach: one tap, like Super + number.
                        CompanionWorkspaceStrip(
                            snapshot,
                            enabled,
                            onSelect = { id ->
                                companionWorkspaceTargetAction(snapshot, enabled, id)?.let { invoke(it.scopedTo(snapshot)) }
                            },
                            modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp, bottom = 4.dp),
                            touch = true,
                            onMenu = onMenu,
                        )
                        CompanionWindowCarousel(snapshot, enabled, invoke, unavailableReason, onOverview)
                    }
                }
                if ((!videoOnly || live) && !phoneBar) {
                    Row(
                        Modifier.widthIn(max = 550.dp).fillMaxWidth()
                            .padding(
                                horizontal = if (floatingControls) 0.dp else 12.dp,
                                vertical = if (videoOnly || floatingControls) 0.dp else 8.dp,
                            )
                            .border(Dp.Hairline, colors.outlineVariant, RectangleShape).background(colors.surface).heightIn(min = 48.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (!videoOnly) {
                            FineControlDockButton(
                                "Windows",
                                com.lumina.ui.components.home.OmarchyHomeIcons.Grid,
                                onOverview,
                                Modifier.weight(1f).semantics { contentDescription = localizedWindows },
                                compact = compactDock,
                            )
                        }
                        FineControlDockButton(
                            "Keyboard",
                            com.lumina.ui.components.home.OmarchyHomeIcons.Keyboard,
                            ::openKeyboard,
                            Modifier.weight(1f).semantics {
                                if (!keyboardGate.enabled) stateDescription = keyboardStateDescription
                            },
                            compact = compactDock,
                            enabled = keyboardGate.enabled,
                        )
                        // The Omarchy menu and pinned buttons open from the ⣿ button beside the
                        // workspaces, exactly where Omarchy keeps its menu, so the dock doesn't repeat it.
                        // Closing the overlaid controls returns to the same full-screen view (RVW-T).
                        if (immersive) {
                            FineControlDockButton(
                                "Hide",
                                com.lumina.ui.components.home.OmarchyHomeIcons.ChevronDown,
                                { controlsExpanded = false },
                                Modifier.weight(1f).semantics { contentDescription = localizedHideWindowControls },
                                compact = compactDock,
                            )
                        }
                    }
                }
            }
        }
        val keyboardPanel: @Composable () -> Unit = {
            val focused = snapshot.windows.firstOrNull { it.focused }
            CompanionStreamKeyboard(
                visible = streamKeyboardVisibility(keyboard, keyboardGate),
                draft = keyboardDraft,
                onDraftChange = {
                    if (keyboardDrafts.size >= 32 && keyboardTarget !in keyboardDrafts) keyboardDrafts.remove(keyboardDrafts.keys.first())
                    keyboardDrafts[keyboardTarget] = it
                },
                // Delivery bookkeeping is session-owned (N03): the correlated
                // companion result or the literal route's sent-quiet record
                // drives Retry/Send again/Edit, keyed by operation id. The
                // submit decision arrives asynchronously — the composer clears
                // its draft only once the session has RESERVED the record; a
                // refusal returns its reason so the draft stays and shows
                // inline. "Send to the focused window" is the explicit unbound
                // opt-in for a companion-bound record.
                pending = textSubmissions[keyboardTarget].orEmpty(),
                onSubmitText = (keyboardGate.enabled && textSubmitAvailable).takeIf { it }?.let { _ ->
                    { text, onDecided -> onSubmitText(keyboardTarget, text, onDecided) }
                },
                onRetryText = { opId, onDecided -> onRetryText(keyboardTarget, opId, onDecided) },
                onSendToCurrentText = { opId, onDecided -> onSendToCurrentText(keyboardTarget, opId, onDecided) },
                onDiscardText = { opId -> onDismissText(keyboardTarget, opId) },
                onEditText = { record ->
                    // Edit pulls the record's text back into THIS target's draft
                    // slot; a different target's draft is never clobbered.
                    keyboardDrafts[keyboardTarget] = record.text
                    onDismissText(keyboardTarget, record.opId)
                },
                targetLabel = focused?.let { streamKeyboardTargetLabel(it.title, it.app, null) },
                onDismiss = {
                    keyboardPanelState.closeComposer()
                    keyboard = false
                },
                onInput = { sendLiteral(listOf(it)) },
                onChord = { sendLiteral(it) },
                targetKey = Pair(snapshot.generation, keyboardTarget),
                panelState = keyboardPanelState,
            )
        }
        val panel: @Composable () -> Unit = {
            if (pictureOnly) {
                // Nothing over the picture in picture-in-picture.
            } else if (modalToolsOpen) {
                // Modal tools own the only interactive overlay until dismissed.
            } else if (floatingControls) {
                Box(Modifier.fillMaxWidth()) {
                    NativeVideoOverlay(Alignment.BottomEnd) {
                        Box(Modifier.widthIn(max = 440.dp).padding(end = 12.dp, bottom = 12.dp), contentAlignment = Alignment.BottomEnd) {
                            if (keyboard) {
                                keyboardPanel()
                            } else if (videoOnly && live) {
                                Surface(
                                    color = colors.surfaceContainerLow,
                                    contentColor = colors.onSurface,
                                    shape = RoundedCornerShape(4.dp),
                                    border = BorderStroke(Dp.Hairline, colors.outlineVariant),
                                ) {
                                    FineControlDockButton(
                                        "Keyboard",
                                        com.lumina.ui.components.home.OmarchyHomeIcons.Keyboard,
                                        ::openKeyboard,
                                        Modifier.width(124.dp),
                                        compact = false,
                                        enabled = keyboardGate.enabled,
                                    )
                                }
                            } else if (!videoOnly && controlsExpanded && immersive) {
                                // Only in full screen, where the header (with Windows) is hidden.
                                dock(Modifier.fillMaxWidth())
                            }
                        }
                    }
                }
            } else {
                NativeVideoOverlay(Alignment.BottomCenter) {
                    Column(Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(if (videoOnly) 0.dp else 4.dp)) {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            Box(Modifier.widthIn(max = 440.dp).fillMaxWidth()) {
                                // On a phone, typing and the trackpad dock under the picture instead.
                                if (!phoneBar) keyboardPanel()
                            }
                        }
                        if ((!keyboard || !keyboardGate.enabled) && controlsExpanded) {
                            dock(Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
        // A single composition slot keeps the native presenter mounted. Floating controls sit
        // over the picture; on a phone, the keyboard strip and the trackpad dock below it and
        // the picture makes room, so nothing you need to see is covered.
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                video(Modifier.fillMaxSize())
                Box(Modifier.align(Alignment.BottomCenter)) { panel() }
            }
            if (phoneBar && !pictureOnly && !modalToolsOpen) {
                when {
                    trackpad -> CompanionTrackpadPanel(
                        videoSize = videoSize,
                        enabled = !interactionsBlocked,
                        onInput = sendLiteral,
                        onWorkspaceSwipe = { direction ->
                            adjacentWorkspace(snapshot, direction)
                                ?.let { companionWorkspaceTargetAction(snapshot, enabled, it) }
                                ?.let { invoke(it.scopedTo(snapshot)) }
                        },
                        onDismiss = { trackpad = false },
                        onKeyboard = if (phoneKeyboardEnabled) ::openKeyboard else null,
                    )
                    keyboard && keyboardGate.enabled -> CompanionTypingStrip(
                        enabled = !interactionsBlocked,
                        onInput = sendLiteral,
                        onTrackpad = ::openTrackpad,
                        onClose = {
                            keyboardPanelState.closeComposer()
                            keyboard = false
                        },
                    )
                }
            }
        }
        if (stream.audioHealth.error != null || inputInterruption != null) {
            Box(Modifier.align(Alignment.TopCenter)) {
                NativeVideoOverlay(Alignment.TopCenter) {
                    Column(Modifier.widthIn(max = 480.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        stream.audioHealth.error?.let { message ->
                            Text(
                                message,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onErrorContainer,
                                modifier = Modifier.background(colors.errorContainer).padding(12.dp),
                            )
                        }
                        inputInterruption?.let { interruption ->
                            LiteralInputInterruptionLine(interruption = interruption, onDismiss = onDismissInputInterruption)
                        }
                    }
                }
            }
        }
    }
    if (pairingDialog) {
        OmarchyAlertDialog(
            onDismissRequest = { if (!pairing) pairingDialog = false },
            title = { Text(stringResource(Res.string.ux_screen_setup)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (pairingPin == null) {
                        Text(stringResource(Res.string.ux_screen_pair_body, host ?: "your computer"))
                    } else {
                        // Say exactly where the PIN goes: Sunshine's own web page, on the other computer.
                        Text("On ${host ?: "that computer"}, open Sunshine’s page and enter this PIN under PIN:")
                        Text(pairingPin, style = MaterialTheme.typography.displaySmall.copy(letterSpacing = 6.sp))
                        com.lumina.ui.components.home.MonoBlock("https://localhost:47990/pin")
                        Text(
                            stringResource(Res.string.ui_lumina_continues_by_itself_once_the_pin_is_ac_19d67b),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    error?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = {
                OmarchyTextButton(onClick = onPair, enabled = !pairing && pairingPin == null) {
                    Text(stringResource(if (pairing) Res.string.ux_pairing_busy else Res.string.ux_start_pairing))
                }
            },
            dismissButton = {
                OmarchyTextButton(onClick = {
                    onCancelPair()
                    pairingDialog = false
                }) { Text(stringResource(Res.string.cancel)) }
            },
        )
    }
}

/**
 * ONE updatable state line for interrupted raw input (4c): repeated failed or
 * uncertain batches update this line instead of stacking a snackbar per
 * batch. "Details" expands the bounded per-batch diagnostics; dismissing is
 * always the user's call.
 */
@Composable
private fun LiteralInputInterruptionLine(
    interruption: com.lumina.ui.viewmodel.session.LiteralInputInterruption,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val localizedDismissInputInterruptionNotice = stringResource(Res.string.ui_dismiss_input_interruption_notice_928648)

    val colors = MaterialTheme.colorScheme
    // Not keyed on the notice: each new failed batch UPDATES the line, and a
    // reader must not have Details snapped shut by the update. Dismiss removes
    // the line from composition, so the next notice starts closed.
    var detailsOpen by rememberSaveable { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = colors.surface.copy(alpha = 0.96f),
        border = BorderStroke(1.dp, colors.outlineVariant),
        modifier = modifier.padding(8.dp).widthIn(max = 440.dp),
    ) {
        Column(Modifier.padding(start = 12.dp, top = 2.dp, end = 2.dp, bottom = 2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(Res.string.ui_remote_input_was_interrupted_c105bc),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.error,
                )
                OmarchyTextButton(onClick = { detailsOpen = !detailsOpen }) {
                    Text(if (detailsOpen) "Hide details" else "Details")
                }
                IconButton(onClick = onDismiss) {
                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Close, localizedDismissInputInterruptionNotice)
                }
            }
            AnimatedVisibility(detailsOpen) {
                Column(
                    Modifier.fillMaxWidth().heightIn(max = 120.dp).verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        "${interruption.failures} interrupted input ${if (interruption.failures == 1) "batch" else "batches"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                    // Newest first: the latest failure is the one to read first.
                    interruption.details.asReversed().forEach { detail ->
                        Text(
                            detail,
                            Modifier.fillMaxWidth().padding(vertical = 1.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

/**
 * Video-off copy that never promises controls the session lacks (RVW-BB): a
 * companion-capable host keeps window/desktop actions AND literal input (they
 * travel the session connection with the video stopped); a Sunshine-only host
 * has no controls without its stream.
 */
internal fun videoOffEmptyStateBody(companionSupported: Boolean): String = if (companionSupported) {
    "You can still switch windows, use desktop actions, and type."
} else {
    "Turn video back on to see and control this computer."
}

/** Stack labels only where horizontal controls would crowd the available width. */
@Composable
private fun FineControlDockButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    enabled: Boolean = true,
) {
    OmarchyTextButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = if (compact) 56.dp else 48.dp),
        shape = RoundedCornerShape(3.dp),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
    ) {
        if (compact) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Icon(icon, null, Modifier.size(18.dp))
                Text(
                    label,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
        } else {
            Icon(icon, null, Modifier.size(18.dp))
            Spacer(Modifier.width(7.dp))
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
        }
    }
}

/** A floating control in the thumb's corner: big enough to hit without looking. */
/**
 * Picking windows up is the best thing a touch screen does here, and nothing else would
 * tell you it exists. Said once, at the top where it doesn't cover the thumb's corner;
 * gone after the first lift, a tap, or a few seconds.
 */
@Composable
private fun BoxScope.LiftHint(visible: Boolean, lifting: Boolean) {
    // Desktop and controller-only surfaces never offer this phone gesture.
    // Keep its persisted preference outside those compositions altogether.
    if (!visible) return
    val config: com.lumina.domain.repository.ConfigRepository = org.koin.compose.koinInject()
    var seen by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(Unit) { seen = config.getConfig().viewer.liftHintSeen }
    val scope = rememberCoroutineScope()
    fun dismiss() {
        if (seen == false) {
            seen = true
            scope.launch { config.updateConfig { c -> c.copy(viewer = c.viewer.copy(liftHintSeen = true)) } }
        }
    }
    LaunchedEffect(lifting) { if (lifting) dismiss() }
    LaunchedEffect(visible, seen) {
        if (visible && seen == false) {
            kotlinx.coroutines.delay(9_000)
            dismiss()
        }
    }
    androidx.compose.animation.AnimatedVisibility(
        visible = visible && seen == false,
        enter = androidx.compose.animation.fadeIn(),
        exit = androidx.compose.animation.fadeOut(),
        modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp, start = 16.dp, end = 16.dp),
    ) {
        Surface(
            onClick = ::dismiss,
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.92f),
            contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        ) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Drag, null, Modifier.size(18.dp))
                Text(
                    stringResource(Res.string.ui_touch_and_hold_a_window_to_pick_it_up_drop_it_2e89d4),
                    Modifier.padding(start = 10.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun ThumbButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(6.dp),
        color = colors.surfaceContainerHigh.copy(alpha = 0.94f),
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.outlineVariant),
        shadowElevation = 6.dp,
        modifier = Modifier.size(56.dp).semantics { contentDescription = label },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(24.dp))
        }
    }
}
