package com.lumina.ui.components.session

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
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
import com.lumina.ui.platform.LuminaBackHandler
import com.lumina.ui.platform.NativeVideoOverlay
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.platform.reducedMotionRequested
import com.lumina.ui.platform.sunshineHardwareInput
import com.lumina.ui.render.SunshineVideoSurface
import com.lumina.ui.res.*
import com.lumina.ui.text.UiText
import com.lumina.ui.text.asString
import com.lumina.ui.viewmodel.session.DESKTOP_COMPOSER_TARGET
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
    onSubmitText: (target: String, text: String, onDecided: (UiText?) -> Unit) -> Unit = { _, _, _ -> },
    onRetryText: (target: String, opId: String, onDecided: (UiText?) -> Unit) -> Unit = { _, _, _ -> },
    onDismissText: (target: String, opId: String) -> Unit = { _, _ -> },
    /** The explicit unbound opt-in for a companion-bound record: send its text to whatever is focused NOW. */
    onSendToCurrentText: (target: String, opId: String, onDecided: (UiText?) -> Unit) -> Unit = { _, _, _ -> },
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
    onLeave: (() -> Unit)? = null,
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
    val l10nVideoIsTurnedOff = stringResource(Res.string.session_video_is_turned_off)
    val l10nLiveVideoIsNot = stringResource(Res.string.session_live_video_is_not_streaming)
    val l10nDesktopInputIsDisabled = stringResource(Res.string.session_desktop_input_is_disabled)
    val l10nTrackpad = stringResource(Res.string.session_trackpad)
    val l10nKeyboard = stringResource(Res.string.session_keyboard)
    val l10nConnectionInterrupted = stringResource(Res.string.session_connection_interrupted)
    val l10nVideoIsTurnedOff2 = stringResource(Res.string.session_video_is_turned_off_2)
    val l10nVideoInterrupted = stringResource(Res.string.session_video_interrupted)
    val l10nUpdatingVideo = stringResource(Res.string.session_updating_video)
    val l10nTurnVideoOn = stringResource(Res.string.session_turn_video_on)
    val l10nThePictureStoppedUpdating = stringResource(Res.string.session_the_picture_stopped_updating_controls_still)
    val l10nThePictureStoppedUpdating2 = stringResource(Res.string.session_the_picture_stopped_updating_but_every)
    val l10nReconnect = stringResource(Res.string.session_reconnect)
    val l10nRetryVideo = stringResource(Res.string.session_retry_video)
    val l10nScreenConnectionUnavailable = stringResource(Res.string.session_screen_connection_unavailable)
    val l10nTheStreamStopped = stringResource(Res.string.session_the_stream_stopped)
    val l10nPairWithSunshine = stringResource(Res.string.session_pair_with_sunshine)
    val l10nOnceSoThisDevice = stringResource(Res.string.session_once_so_this_device_can_see)
    val l10nShowWindowControls = stringResource(Res.string.session_show_window_controls)
    val l10nExitFullScreen = stringResource(Res.string.session_exit_full_screen)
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
    // Back closes what's docked under the picture first (the system keyboard, if up, takes
    // the first Back itself); only with nothing open does Back leave the session.
    LuminaBackHandler(enabled = trackpad || keyboard) {
        if (trackpad) {
            trackpad = false
        } else {
            keyboardPanelState.closeComposer()
            keyboard = false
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
    // Upright on a phone, open a streamed desktop zoomed rather than as a thin band (see
    // RemoteDesktopCanvas, which does the same for the native picture).
    var openedReadable by remember { mutableStateOf(false) }
    LaunchedEffect(viewport, live) {
        if (openedReadable || !live || nativeVideo != null || !prefersOnScreenKeyboard || viewport.width <= 0f) return@LaunchedEffect
        openedReadable = true
        val zoom = readableOpeningZoom(viewport.height / (viewport.width * videoSize.height / videoSize.width))
        if (zoom > 1f && transform == SunshineViewportTransform()) transform = SunshineViewportTransform(zoom)
    }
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
        }.fillMaxSize().then(
            // The session already sits above the navigation bar; the keyboard's height includes
            // that bar, so counting it again left a band of empty space over the keyboard.
            if (keyboard) Modifier.windowInsetsPadding(WindowInsets.ime.exclude(WindowInsets.navigationBars)) else Modifier,
        ),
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
                                !videoWanted -> l10nVideoIsTurnedOff
                                !live -> l10nLiveVideoIsNot
                                else -> l10nDesktopInputIsDisabled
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
                // In step with the docked panel: they shrink away into the corner as it starts to
                // rise, and grow back out of it once it has slid away.
                val dockDuration = motionDuration * 3 / 2
                AnimatedVisibility(
                    visible = phoneBar && !keyboard && !trackpad && !modalToolsOpen && !liftState.lifting && !pictureOnly,
                    modifier = Modifier.align(Alignment.BottomEnd),
                    enter = scaleIn(
                        tween(motionDuration, delayMillis = dockDuration * 2 / 3, easing = FastOutSlowInEasing),
                        initialScale = 0.6f,
                        transformOrigin = TransformOrigin(1f, 1f),
                    ) + fadeIn(tween(motionDuration, delayMillis = dockDuration * 2 / 3)),
                    exit = scaleOut(
                        tween(motionDuration * 2 / 3, easing = FastOutSlowInEasing),
                        targetScale = 0.6f,
                        transformOrigin = TransformOrigin(1f, 1f),
                    ) + fadeOut(tween(motionDuration * 2 / 3)),
                ) {
                    Row(
                        Modifier.padding(end = 16.dp, bottom = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        ThumbButton(
                            com.lumina.ui.components.home.OmarchyHomeIcons.Trackpad,
                            l10nTrackpad,
                            // The trackpad drives the remote pointer: like the keyboard, it needs input.
                            enabled = phoneKeyboardEnabled && !interactionsBlocked,
                            onClick = ::openTrackpad,
                        )
                        ThumbButton(
                            com.lumina.ui.components.home.OmarchyHomeIcons.Keyboard,
                            l10nKeyboard,
                            enabled = phoneKeyboardEnabled && !interactionsBlocked,
                            onClick = ::openKeyboard,
                        )
                    }
                }
                if (nativeVideo != null && (!nativeVideo.enabled || !nativeVideo.connected || videoStalled)) {
                    Surface(color = colors.background, modifier = Modifier.fillMaxSize()) {
                        Column(
                            Modifier.fillMaxSize().padding(24.dp).semantics { liveRegion = LiveRegionMode.Polite },
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                        ) {
                            Text(
                                when {
                                    !nativeVideo.connected -> nativeVideo.status(videoStalled)?.asString() ?: l10nConnectionInterrupted
                                    !nativeVideo.enabled -> l10nVideoIsTurnedOff2
                                    else -> l10nVideoInterrupted
                                },
                                modifier = Modifier.widthIn(max = EmptyStateBodyWidth),
                                textAlign = TextAlign.Center,
                                style = MaterialTheme.typography.titleMedium,
                            )
                            if (nativeVideo.connected && !nativeVideo.enabled) {
                                Text(
                                    stringResource(Res.string.ui_keyboard_and_desktop_controls_remain_availabl_6968f5),
                                    modifier = Modifier.widthIn(max = EmptyStateBodyWidth),
                                    style = MaterialTheme.typography.bodyMedium,
                                    textAlign = TextAlign.Center,
                                    color = colors.onSurfaceVariant,
                                )
                                OmarchyButton(onClick = onEnableVideo, enabled = !nativeVideo.changing) {
                                    Text(if (nativeVideo.changing) l10nUpdatingVideo else l10nTurnVideoOn)
                                }
                            } else {
                                if (nativeVideo.connectionStatus == com.lumina.domain.model.ConnectionStatus.CONNECTING ||
                                    nativeVideo.connectionStatus == com.lumina.domain.model.ConnectionStatus.NEGOTIATING ||
                                    nativeVideo.connectionStatus == com.lumina.domain.model.ConnectionStatus.RECONNECTING
                                ) {
                                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                                } else {
                                    OmarchyButton(onClick = onRetryVideo ?: onRetry) {
                                        Text(stringResource(Res.string.session_diagnostic_reconnect))
                                    }
                                }
                                if (!nativeVideo.connected && onLeave != null) {
                                    OmarchyTextButton(onClick = onLeave) {
                                        Text(stringResource(Res.string.session_exit_session))
                                    }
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
                                            l10nThePictureStoppedUpdating
                                        } else {
                                            l10nThePictureStoppedUpdating2
                                        },
                                        modifier = Modifier.widthIn(max = EmptyStateBodyWidth),
                                        style = MaterialTheme.typography.bodyMedium,
                                        textAlign = TextAlign.Center,
                                        color = colors.onSurfaceVariant,
                                    )
                                    onRetryVideo?.let { retry ->
                                        OmarchyButton(onClick = retry) {
                                            Text(if (retryVideoReconnectsSession) l10nReconnect else l10nRetryVideo)
                                        }
                                    }
                                    if (videoOnly && onLeave != null) {
                                        OmarchyTextButton(onClick = onLeave) {
                                            Text(stringResource(Res.string.session_exit_session))
                                        }
                                    }
                                }
                                !videoWanted -> {
                                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Monitor, null, Modifier.size(28.dp))
                                    Text(stringResource(Res.string.ui_video_is_off_78d58e), style = MaterialTheme.typography.titleMedium)
                                    Text(
                                        stringResource(videoOffEmptyStateBody(snapshot.supported)),
                                        modifier = Modifier.widthIn(max = EmptyStateBodyWidth),
                                        style = MaterialTheme.typography.bodyMedium,
                                        textAlign = TextAlign.Center,
                                        color = colors.onSurfaceVariant,
                                    )
                                    OmarchyButton(onClick = onEnableVideo) { Text(stringResource(Res.string.ui_turn_on_video_ccdbfc)) }
                                }
                                pairing -> {
                                    com.lumina.ui.components.LuminaLoadingIndicator(size = 24.dp)
                                    Text(stringResource(Res.string.ui_waiting_for_pairing_ddef1c))
                                }
                                failure != null || stream.phase == SunshineStreamPhase.FAILED -> {
                                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.WifiOff, null, Modifier.size(28.dp))
                                    Text(
                                        if (videoOnly) l10nScreenConnectionUnavailable else l10nVideoInterrupted,
                                        style = MaterialTheme.typography.titleMedium,
                                        textAlign = TextAlign.Center,
                                    )
                                    Text(
                                        failure ?: l10nTheStreamStopped,
                                        modifier = Modifier.widthIn(max = EmptyStateBodyWidth),
                                        style = MaterialTheme.typography.bodyMedium,
                                        textAlign = TextAlign.Center,
                                        color = colors.onSurfaceVariant,
                                    )
                                    // Retry is the way out, so it is the filled button, unless setting up
                                    // screen viewing is (then that one is, and Retry steps back to text).
                                    val needsSetup = !paired && failure?.contains("pair", ignoreCase = true) == true
                                    if (needsSetup) {
                                        OmarchyTextButton(onClick = onRetry) { Text(stringResource(Res.string.ui_retry_connection_eccee4)) }
                                    } else {
                                        OmarchyButton(onClick = onRetry) { Text(stringResource(Res.string.ui_retry_connection_eccee4)) }
                                    }
                                    if (needsSetup) {
                                        OmarchyButton(onClick = {
                                            pairingDialog = true
                                        }) { Text(stringResource(Res.string.ux_screen_setup)) }
                                    }
                                    if (videoOnly && onLeave != null) {
                                        OmarchyTextButton(onClick = onLeave) {
                                            Text(stringResource(Res.string.session_exit_session))
                                        }
                                    }
                                }
                                // Not paired yet is a step to take, not a failure.
                                !paired -> {
                                    Icon(com.lumina.ui.components.home.OmarchyHomeIcons.ScreenShare, null, Modifier.size(28.dp))
                                    Text(
                                        if (videoOnly) l10nPairWithSunshine else stringResource(Res.string.ux_screen_setup),
                                        style = MaterialTheme.typography.titleMedium,
                                    )
                                    Text(
                                        if (videoOnly) {
                                            l10nOnceSoThisDevice
                                        } else {
                                            stringResource(
                                                Res.string.ux_screen_setup_body,
                                            )
                                        },
                                        modifier = Modifier.widthIn(max = EmptyStateBodyWidth),
                                        style = MaterialTheme.typography.bodyMedium,
                                        textAlign = TextAlign.Center,
                                        color = colors.onSurfaceVariant,
                                    )
                                    OmarchyButton(onClick = { pairingDialog = true }) { Text(stringResource(Res.string.ux_screen_setup)) }
                                }
                                else -> {
                                    com.lumina.ui.components.LuminaLoadingIndicator(size = 24.dp)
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
                        shape = RoundedCornerShape(4.dp),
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
                            shape = RoundedCornerShape(4.dp),
                            color = colors.surface.copy(alpha = .94f),
                            border = BorderStroke(1.dp, colors.outlineVariant),
                            modifier = Modifier.size(48.dp),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    com.lumina.ui.components.home.OmarchyHomeIcons.ChevronUp,
                                    l10nShowWindowControls,
                                    Modifier.size(22.dp),
                                )
                            }
                        }
                        if (immersive) {
                            Surface(
                                onClick = onExitImmersive,
                                shape = RoundedCornerShape(4.dp),
                                color = colors.surface.copy(alpha = .94f),
                                border = BorderStroke(1.dp, colors.outlineVariant),
                                modifier = Modifier.size(48.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        com.lumina.ui.components.home.OmarchyHomeIcons.FullscreenExit,
                                        l10nExitFullScreen,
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
            CompanionRemoteDock(
                dockModifier = dockModifier,
                snapshot = snapshot,
                enabled = enabled,
                invoke = invoke,
                unavailableReason = unavailableReason,
                onOverview = onOverview,
                onMenu = onMenu,
                floatingControls = floatingControls,
                compactDock = compactDock,
                motionDuration = motionDuration,
                phoneBar = phoneBar,
                controlsExpanded = controlsExpanded,
                keyboard = keyboard,
                hideWindowStrip = hideWindowStrip,
                videoOnly = videoOnly,
                live = live,
                immersive = immersive,
                keyboardGate = keyboardGate,
                keyboardStateDescription = keyboardStateDescription,
                openKeyboard = ::openKeyboard,
                onHideControls = { controlsExpanded = false },
            )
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
                targetLabel = focused?.let { streamKeyboardTargetLabel(it.title, windowAppName(it.app), null).asString() },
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
                                        l10nKeyboard,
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
            // The docked trackpad and typing strip rise from the bottom edge and sink back into
            // it, as the system keyboard does, and the picture eases into the room they leave.
            val dock = when {
                !phoneBar || pictureOnly || modalToolsOpen -> PhoneDock.None
                trackpad -> PhoneDock.Trackpad
                keyboard && keyboardGate.enabled -> PhoneDock.Typing
                else -> PhoneDock.None
            }
            AnimatedContent(
                targetState = dock,
                // Full width throughout: only the height grows, so the panel rises rather than
                // swelling out of a corner.
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.BottomCenter,
                transitionSpec = {
                    // A solid slide, no fade: the panel moves as one piece, exactly as fast as the
                    // room under the picture opens or closes, so its top edge never leaves the
                    // picture's bottom edge.
                    val duration = motionDuration * 3 / 2
                    slideInVertically(tween(duration, easing = FastOutSlowInEasing)) { it } togetherWith
                        slideOutVertically(tween(duration, easing = FastOutSlowInEasing)) { it } using
                        SizeTransform(clip = true) { _, _ -> tween(duration, easing = FastOutSlowInEasing) }
                },
                label = "phone dock",
            ) { shown ->
                when (shown) {
                    PhoneDock.Trackpad -> CompanionTrackpadPanel(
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
                    PhoneDock.Typing -> CompanionTypingStrip(
                        enabled = !interactionsBlocked,
                        onInput = sendLiteral,
                        onTrackpad = ::openTrackpad,
                        onClose = {
                            keyboardPanelState.closeComposer()
                            keyboard = false
                        },
                    )
                    // Full width even when empty, so only the height animates.
                    PhoneDock.None -> Spacer(Modifier.fillMaxWidth())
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
                        Text(stringResource(Res.string.ux_screen_pair_body, host ?: stringResource(Res.string.sui_your_computer)))
                    } else {
                        // Say exactly where the PIN goes: Sunshine's own web page, on the other computer.
                        Text(
                            if (host != null) {
                                stringResource(Res.string.sui_sunshine_pin_where_host, host)
                            } else {
                                stringResource(Res.string.sui_sunshine_pin_where)
                            },
                        )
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

/** Centered empty-state copy wraps at a reading width instead of running across a wide window. */
private val EmptyStateBodyWidth = 360.dp

/** What docks under the picture on a phone. */
private enum class PhoneDock { None, Trackpad, Typing }
