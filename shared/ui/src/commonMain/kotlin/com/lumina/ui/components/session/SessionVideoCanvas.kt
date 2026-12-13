package com.lumina.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.RemotePointerMode
import com.lumina.domain.model.ViewportPreset
import com.lumina.domain.security.allowsInput
import com.lumina.engine.protocol.CollaboratorCursor
import com.lumina.engine.protocol.VideoFrame
import com.lumina.ui.components.LuminaLoadingIndicator
import com.lumina.ui.components.NotSharingIllustration
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.platform.rememberLuminaHaptics
import com.lumina.ui.platform.sessionHardwareInput
import com.lumina.ui.platform.supportsPinchZoomViewport
import com.lumina.ui.platform.usesGpuVideoSurface
import com.lumina.ui.render.GpuVideoSurface
import com.lumina.ui.render.VideoFrameRenderer
import com.lumina.ui.res.*
import com.lumina.ui.screens.connectingMessage
import com.lumina.ui.screens.followCameraPan
import com.lumina.ui.screens.luminaSpringViewportGestures
import com.lumina.ui.theme.LocalLuminaExpressiveTokens
import com.lumina.ui.theme.LuminaCorners
import com.lumina.ui.viewmodel.SessionViewModel
import com.lumina.ui.viewmodel.session.FittedViewportTransform
import com.lumina.ui.viewmodel.session.SessionViewportTransform
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * Session video surface: subscribes to the frame flow, renders each frame to a
 * [Canvas] (or GPU surface), routes pointer input through [SessionGestureHandler]
 * math, and paints collaborator/trackpad cursors. Extracted verbatim from
 * [com.lumina.ui.screens.SessionScreen]; [SessionVideoRegion] is the wiring
 * entry point used by the screen.
 *
 * Frame delivery is draw-phase-only: [frameFlow] feeds snapshot state that no
 * composition reads directly, and the [Canvas] draw lambda is its sole reader,
 * so an incoming frame (up to 60fps) invalidates the draw scope alone — the
 * composable subtree, the pointer-input coroutines and the gesture modifiers
 * never re-run for a new frame. Composition observes only rarely-changing
 * projections (frame dimensions, first-frame flags) via [derivedStateOf].
 */
@Composable
internal fun RemoteDesktopCanvas(
    frameFlow: StateFlow<VideoFrame?>,
    viewportPreset: ViewportPreset,
    smoothScaling: Boolean = true,
    /** The pinch camera's owner; observed here only, so a pinch recomposes the picture alone. */
    viewportTransform: StateFlow<SessionViewportTransform> = FittedViewportTransform,
    collaboratorCursorFlow: StateFlow<List<CollaboratorCursor>>,
    remoteCursorFlow: StateFlow<com.lumina.engine.protocol.RemoteCursor?> = EmptyRemoteCursorFlow,
    connectionStatus: ConnectionStatus,
    remoteInputEnabled: Boolean = false,
    embeddedCursor: Boolean = false,
    pointerMode: RemotePointerMode = RemotePointerMode.TRACKPAD,
    trackpadCursorX: Float = 0.5f,
    trackpadCursorY: Float = 0.5f,
    collaborationPointerEnabled: Boolean = false,
    onPointerMove: (Float, Float, Boolean) -> Unit = { _, _, _ -> },
    onAbsoluteTap: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteMove: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteButtonDown: (Float, Float, Int) -> Unit = { _, _, _ -> },
    onAbsoluteButtonUp: (Int) -> Unit = {},
    onTrackpadTap: () -> Unit = {},
    onTrackpadDrag: (Float, Float, Float, Float) -> Unit = { _, _, _, _ -> },
    onRightClick: (Float, Float) -> Unit = { _, _ -> },
    onMouseScroll: (Int, Int) -> Unit = { _, _ -> },
    onTouchScroll: (Float, Float) -> Unit = { _, _ -> },
    onViewportTransform: (Float, Float, Float) -> Unit = { _, _, _ -> },
    /** The focused window as fractions of the picture, for where a zoomed session opens. */
    openingFocus: () -> Rect? = { null },
    hardwareInput: Modifier = Modifier,
    /** Observes physical typing on the focused surface, separately from local keycap dispatch. */
    onPhysicalKeyDown: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    onFramePresented: (Long?) -> Unit = {},
    pictureOnly: Boolean = false,
) {
    val l10nControlsFloatOverThe = stringResource(Res.string.session_controls_float_over_the_video_once)
    val localizedRemoteDesktopVideo = stringResource(Res.string.ui_remote_desktop_video_3d41ec)

    val physicalTypingObserver = if (onPhysicalKeyDown != null) {
        val windowFocused = LocalWindowInfo.current.isWindowFocused
        Modifier.onPreviewKeyEvent { event ->
            if (remoteInputEnabled && windowFocused && event.type == KeyEventType.KeyDown) {
                onPhysicalKeyDown()
            }
            false
        }
    } else {
        Modifier
    }
    // Frame holder read ONLY inside the Canvas draw lambda below; writing it
    // invalidates the draw phase, not composition.
    val frameState = remember { mutableStateOf<VideoFrame?>(null) }
    val frameCache = remember { DrawPhaseFrameCache(VideoFrameRenderer()::render) }
    LaunchedEffect(frameFlow) {
        frameCache.bitmapFor(null)
        frameFlow.collect { frame ->
            if (frame == null) frameCache.bitmapFor(null)
            frameState.value = frame
        }
    }
    // Rarely-changing projections: derivedStateOf notifies composition only
    // when the projected value changes, so these reads recompose on the first
    // frame or a resolution change — never per frame.
    val frameSize = remember { derivedStateOf { frameState.value?.let { it.width to it.height } } }
    val nativeSessionGeneration = remember { derivedStateOf { frameState.value?.nativeSessionGeneration ?: 0L } }
    val hasFrame = remember { derivedStateOf { frameState.value?.isDecodedPicture == true } }
    val composeFrameReady = remember {
        derivedStateOf {
            frameState.value?.let { it.isDecodedPicture && (it.data.isNotEmpty() || it.nativeSessionGeneration > 0L) } == true
        }
    }
    // Attach the native surface as soon as dimensions are known. Waiting for an
    // empty-data frame deadlocks bootstrap on desktop: the decoder only emits
    // surface metadata after a presentation surface has been attached.
    val gpuSurfaceActive = remember { derivedStateOf { usesGpuVideoSurface && frameState.value != null } }
    val transform by viewportTransform.collectAsState()
    val viewportZoom = transform.zoom
    val viewportPanX = transform.panX
    val viewportPanY = transform.panY
    val phoneFrame = !viewportPreset.isFull
    val tokens = LocalLuminaExpressiveTokens.current
    val viewportHaptics = rememberLuminaHaptics()
    val areaTrackpad = pointerMode == RemotePointerMode.TRACKPAD && prefersOnScreenKeyboard
    // The video area's size and whether two fingers are steering, for the drawing below.
    var areaSize by remember { mutableStateOf(IntSize.Zero) }
    val pinching = remember { mutableStateOf(false) }
    // Upright on a phone, a fitted desktop is a thin band of unreadable text between empty
    // bands. Open such a session zoomed instead (once, and only if nothing has moved the
    // camera yet); Fit or a pinch still shows the whole desktop.
    var openedReadable by remember { mutableStateOf(false) }
    LaunchedEffect(areaSize, frameSize.value) {
        val (frameWidth, frameHeight) = frameSize.value ?: return@LaunchedEffect
        if (pictureOnly || openedReadable || !supportsPinchZoomViewport || !prefersOnScreenKeyboard) return@LaunchedEffect
        if (areaSize.width <= 0 || frameWidth <= 0 || frameHeight <= 0) return@LaunchedEffect
        openedReadable = true
        val fittedHeight = areaSize.width * frameHeight.toFloat() / frameWidth
        val zoom = readableOpeningZoom(areaSize.height / fittedHeight)
        if (zoom > 1f && viewportTransform.value == SessionViewportTransform()) {
            // Open on the window you were using, not on the seam between two windows.
            val area = Size(areaSize.width.toFloat(), areaSize.height.toFloat())
            val pan = openingPan(area, Size(frameWidth.toFloat(), frameHeight.toFloat()), zoom, openingFocus())
            onViewportTransform(zoom, pan.x, pan.y)
        }
    }
    val heldPointer = transform.heldPointer
    val followsPointer = pointerMode == RemotePointerMode.TRACKPAD &&
        (heldPointer == null || heldPointer.x != trackpadCursorX || heldPointer.y != trackpadCursorY)
    val transformModifier =
        if (supportsPinchZoomViewport && viewportZoom > 1f) {
            Modifier.graphicsLayer {
                scaleX = viewportZoom
                scaleY = viewportZoom
                // Zoomed in trackpad mode, the picture is placed from the very pointer position
                // drawn over it in this frame. Waiting for the camera's owner to catch up drew
                // the pointer off centre for a frame on every move: a ghost around its target.
                val followed = if (followsPointer && !pinching.value) {
                    followCameraPan(
                        Offset(trackpadCursorX, trackpadCursorY),
                        viewportZoom,
                        areaSize,
                        frameSize.value?.first ?: 0,
                        frameSize.value?.second ?: 0,
                    )
                } else {
                    null
                }
                translationX = followed?.x ?: viewportPanX
                translationY = followed?.y ?: viewportPanY
            }
        } else {
            Modifier
        }

    val videoStateDescription = stringResource(
        sessionVideoStateDescription(
            connectionStatus = connectionStatus,
            remoteInputEnabled = remoteInputEnabled && !pictureOnly,
            pointerMode = pointerMode,
            hasFrame = hasFrame.value,
        ),
    )

    Box(
        modifier =
        modifier
            .then(physicalTypingObserver)
            .then(hardwareInput)
            .semantics {
                contentDescription = localizedRemoteDesktopVideo
                stateDescription = videoStateDescription
            }
            // Letterboxing belongs to the active host/app theme, rather than a
            // fixed black canvas that fights Omarchy's background color.
            .background(MaterialTheme.colorScheme.background)
            // Trackpad on a touch screen: the whole video area is the trackpad, letterbox
            // included, since a drag moves the pointer relative to where it is.
            .then(
                if (areaTrackpad) {
                    Modifier.sessionVideoCanvasGestures(
                        frameSize.value?.first ?: 0,
                        frameSize.value?.second ?: 0,
                        remoteInputEnabled,
                        collaborationPointerEnabled,
                        pointerMode,
                        haptics = viewportHaptics,
                        onPointerMove = onPointerMove,
                        onTrackpadTap = onTrackpadTap,
                        // This trackpad sits outside the zoomed picture, so its moves are screen pixels:
                        // divided by the zoom, the cursor keeps pace with the finger on screen.
                        onTrackpadDrag = { dx, dy, w, h ->
                            val zoom = viewportTransform.value.zoom.coerceAtLeast(1f)
                            onTrackpadDrag(dx / zoom, dy / zoom, w, h)
                        },
                        onRightClick = onRightClick,
                        onMouseScroll = onMouseScroll,
                    )
                } else {
                    Modifier
                },
            )
            // Pinch and two-finger pan work anywhere in the video area, letterbox included,
            // and read the fingers outside the zoom so the picture stays under them.
            .luminaSpringViewportGestures(
                enabled = supportsPinchZoomViewport && remoteInputEnabled,
                transform = viewportTransform,
                onViewportTransform = onViewportTransform,
                // In trackpad mode the camera keeps the pointer centred while zoomed: where this
                // device put it while moving, where the computer reports it once idle.
                follow = if (followsPointer) Offset(trackpadCursorX, trackpadCursorY) else null,
                frameWidth = frameSize.value?.first ?: 0,
                frameHeight = frameSize.value?.second ?: 0,
                pinchingState = pinching,
                onScroll = onTouchScroll,
            ).onSizeChanged { areaSize = it },
        contentAlignment = Alignment.Center,
    ) {
        val activeFrameSize = frameSize.value
        if (activeFrameSize != null && (composeFrameReady.value || gpuSurfaceActive.value)) {
            val (frameWidth, frameHeight) = activeFrameSize
            val streamModifier =
                if (phoneFrame) {
                    Modifier
                        .width(viewportPreset.widthDp.dp)
                        .height(viewportPreset.heightDp.dp)
                } else {
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(frameWidth.toFloat() / frameHeight.toFloat().coerceAtLeast(1f))
                }

            if (phoneFrame) {
                Surface(
                    modifier = streamModifier,
                    shape = LuminaCorners.Pane,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(2.dp, MaterialTheme.colorScheme.outlineVariant),

                ) {
                    SessionVideoLayer(
                        frameState = frameState,
                        frameCache = frameCache,
                        onFramePresented = onFramePresented,
                        gpuSurface = gpuSurfaceActive.value,
                        nativeSessionGeneration = nativeSessionGeneration.value,
                        frameWidth = frameWidth,
                        frameHeight = frameHeight,
                        smoothScaling = smoothScaling,
                        viewportZoom = viewportZoom,
                        viewportPanX = viewportPanX,
                        viewportPanY = viewportPanY,
                        collaboratorCursorFlow = collaboratorCursorFlow,
                        remoteCursorFlow = remoteCursorFlow,
                        remoteInputEnabled = remoteInputEnabled,
                        embeddedCursor = embeddedCursor && connectionStatus == ConnectionStatus.CONNECTED && hasFrame.value,
                        pointerMode = pointerMode,
                        trackpadCursorX = trackpadCursorX,
                        trackpadCursorY = trackpadCursorY,
                        collaborationPointerEnabled = collaborationPointerEnabled,
                        cursorColor = tokens.gradientPrimary,
                        trackpadCursorColor = MaterialTheme.colorScheme.secondary,
                        onPointerMove = onPointerMove,
                        onAbsoluteTap = onAbsoluteTap,
                        onAbsoluteMove = onAbsoluteMove,
                        onAbsoluteButtonDown = onAbsoluteButtonDown,
                        onAbsoluteButtonUp = onAbsoluteButtonUp,
                        onTrackpadTap = onTrackpadTap,
                        onTrackpadDrag = onTrackpadDrag,
                        onRightClick = onRightClick,
                        onMouseScroll = onMouseScroll,
                        onViewportTransform = onViewportTransform,
                        modifier = Modifier.fillMaxSize().then(transformModifier),
                    )
                }
            } else {
                SessionVideoLayer(
                    frameState = frameState,
                    frameCache = frameCache,
                    onFramePresented = onFramePresented,
                    gpuSurface = gpuSurfaceActive.value,
                    nativeSessionGeneration = nativeSessionGeneration.value,
                    frameWidth = frameWidth,
                    frameHeight = frameHeight,
                    smoothScaling = smoothScaling,
                    viewportZoom = viewportZoom,
                    viewportPanX = viewportPanX,
                    viewportPanY = viewportPanY,
                    collaboratorCursorFlow = collaboratorCursorFlow,
                    remoteCursorFlow = remoteCursorFlow,
                    remoteInputEnabled = remoteInputEnabled,
                    embeddedCursor = embeddedCursor && connectionStatus == ConnectionStatus.CONNECTED && hasFrame.value,
                    pointerMode = pointerMode,
                    trackpadCursorX = trackpadCursorX,
                    trackpadCursorY = trackpadCursorY,
                    collaborationPointerEnabled = collaborationPointerEnabled,
                    cursorColor = tokens.gradientPrimary,
                    trackpadCursorColor = MaterialTheme.colorScheme.secondary,
                    onPointerMove = onPointerMove,
                    onAbsoluteTap = onAbsoluteTap,
                    onAbsoluteMove = onAbsoluteMove,
                    onAbsoluteButtonDown = onAbsoluteButtonDown,
                    onAbsoluteButtonUp = onAbsoluteButtonUp,
                    onTrackpadTap = onTrackpadTap,
                    onTrackpadDrag = onTrackpadDrag,
                    onRightClick = onRightClick,
                    onMouseScroll = onMouseScroll,
                    onViewportTransform = onViewportTransform,
                    modifier = streamModifier.then(transformModifier),
                )
            }
        } else {
            if (!pictureOnly) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    NotSharingIllustration(size = 96.dp)
                    LuminaLoadingIndicator(
                        size = 48.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = connectingMessage(connectionStatus, hasFrame.value),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = l10nControlsFloatOverThe,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.outline,
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }
    }
}

internal fun sessionVideoStateDescription(
    connectionStatus: ConnectionStatus,
    remoteInputEnabled: Boolean,
    pointerMode: RemotePointerMode,
    hasFrame: Boolean,
): StringResource = when (connectionStatus) {
    ConnectionStatus.DISCONNECTED -> Res.string.sui_video_state_disconnected
    ConnectionStatus.CONNECTING, ConnectionStatus.NEGOTIATING -> Res.string.sui_video_state_connecting
    ConnectionStatus.RECONNECTING -> Res.string.sui_video_state_reconnecting
    ConnectionStatus.ERROR -> Res.string.sui_video_state_error
    ConnectionStatus.CONNECTED -> when {
        !hasFrame -> Res.string.sui_video_state_waiting_first_frame
        !remoteInputEnabled -> Res.string.sui_video_state_view_only
        pointerMode == RemotePointerMode.ABSOLUTE -> Res.string.sui_video_state_direct_touch
        else -> Res.string.sui_video_state_trackpad
    }
}

@Composable
private fun SessionVideoLayer(
    frameState: State<VideoFrame?>,
    frameCache: DrawPhaseFrameCache,
    onFramePresented: (Long?) -> Unit,
    gpuSurface: Boolean,
    nativeSessionGeneration: Long,
    frameWidth: Int,
    frameHeight: Int,
    smoothScaling: Boolean,
    viewportZoom: Float,
    viewportPanX: Float,
    viewportPanY: Float,
    collaboratorCursorFlow: StateFlow<List<CollaboratorCursor>>,
    remoteCursorFlow: StateFlow<com.lumina.engine.protocol.RemoteCursor?> = EmptyRemoteCursorFlow,
    remoteInputEnabled: Boolean,
    embeddedCursor: Boolean,
    pointerMode: RemotePointerMode,
    trackpadCursorX: Float,
    trackpadCursorY: Float,
    collaborationPointerEnabled: Boolean,
    cursorColor: Color,
    trackpadCursorColor: Color,
    onPointerMove: (Float, Float, Boolean) -> Unit,
    onAbsoluteTap: (Float, Float) -> Unit,
    onAbsoluteMove: (Float, Float) -> Unit,
    onAbsoluteButtonDown: (Float, Float, Int) -> Unit,
    onAbsoluteButtonUp: (Int) -> Unit,
    onTrackpadTap: () -> Unit,
    onTrackpadDrag: (Float, Float, Float, Float) -> Unit,
    onRightClick: (Float, Float) -> Unit,
    onMouseScroll: (Int, Int) -> Unit,
    onViewportTransform: (Float, Float, Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier) {
        if (gpuSurface) {
            key(nativeSessionGeneration) {
                GpuVideoSurface(
                    width = frameWidth,
                    height = frameHeight,
                    modifier = Modifier.fillMaxSize(),
                    viewportZoom = viewportZoom,
                    viewportPanX = viewportPanX,
                    viewportPanY = viewportPanY,
                    nativeSessionGeneration = nativeSessionGeneration,
                    onFramePresented = onFramePresented,
                )
            }
        }
        // One canvas in every mode: with the GPU surface active the renderer
        // yields no bitmap (empty frame data) and only the cursors paint.
        VideoFrameCanvas(
            frameState = frameState,
            frameCache = frameCache,
            onFramePresented = onFramePresented,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            smoothScaling = smoothScaling,
            viewportZoom = viewportZoom,
            viewportPanX = viewportPanX,
            viewportPanY = viewportPanY,
            collaboratorCursorFlow = collaboratorCursorFlow,
            remoteCursorFlow = remoteCursorFlow,
            remoteInputEnabled = remoteInputEnabled,
            embeddedCursor = embeddedCursor,
            pointerMode = pointerMode,
            trackpadCursorX = trackpadCursorX,
            trackpadCursorY = trackpadCursorY,
            collaborationPointerEnabled = collaborationPointerEnabled,
            cursorColor = cursorColor,
            trackpadCursorColor = trackpadCursorColor,
            onPointerMove = onPointerMove,
            onAbsoluteTap = onAbsoluteTap,
            onAbsoluteMove = onAbsoluteMove,
            onAbsoluteButtonDown = onAbsoluteButtonDown,
            onAbsoluteButtonUp = onAbsoluteButtonUp,
            onTrackpadTap = onTrackpadTap,
            onTrackpadDrag = onTrackpadDrag,
            onRightClick = onRightClick,
            onMouseScroll = onMouseScroll,
            onViewportTransform = onViewportTransform,
            modifier = Modifier.fillMaxSize(),
        )
    }
}

/**
 * Wiring entry point for the session screen: derives the input-enabled flag
 * from [state] and forwards every pointer/viewport callback to [viewModel].
 */
@Composable
internal fun SessionVideoRegion(
    viewModel: SessionViewModel,
    modifier: Modifier = Modifier,
    onPhysicalKeyDown: (() -> Unit)? = null,
    pictureOnly: Boolean = false,
) {
    val connection by viewModel.connectionState.collectAsState()
    val input by viewModel.inputState.collectAsState()
    val display by viewModel.displayState.collectAsState()
    val media by viewModel.mediaState.collectAsState()
    val video by viewModel.videoState.collectAsState()
    val trackpadCursor by viewModel.trackpadCursorFlow.collectAsState()
    val remoteInputEnabled =
        !pictureOnly &&
            connection.connectionStatus == ConnectionStatus.CONNECTED &&
            !input.watchOnlyMode &&
            input.permissions.allowsInput() &&
            (!connection.nativeVideoSession || video.nativeVideoEnabled)
    RemoteDesktopCanvas(
        frameFlow = viewModel.frameFlow,
        onFramePresented = viewModel::noteFramePresented,
        viewportPreset = if (pictureOnly) ViewportPreset.Full else display.viewportPreset,
        smoothScaling = display.smoothScaling,
        viewportTransform = if (pictureOnly) FittedViewportTransform else viewModel.viewportTransformFlow,
        collaboratorCursorFlow = viewModel.collaboratorCursorFlow,
        remoteCursorFlow = viewModel.remoteCursorFlow,
        connectionStatus = connection.connectionStatus,
        remoteInputEnabled = remoteInputEnabled,
        embeddedCursor = video.cursorPresentation == com.lumina.engine.protocol.CursorPresentation.Embedded,
        pointerMode = input.pointerMode,
        trackpadCursorX = trackpadCursor.x,
        trackpadCursorY = trackpadCursor.y,
        collaborationPointerEnabled =
        !pictureOnly &&
            media.collaborationEnabled &&
            connection.connectionStatus == ConnectionStatus.CONNECTED,
        onPointerMove = { x, y, active -> viewModel.reportCursor(x, y, active) },
        onAbsoluteTap = { x, y -> viewModel.sendAbsoluteTap(x, y) },
        onAbsoluteMove = { x, y -> viewModel.sendAbsoluteMove(x, y) },
        onAbsoluteButtonDown = { x, y, button -> viewModel.sendAbsoluteButtonDown(x, y, button) },
        onAbsoluteButtonUp = { button -> viewModel.sendAbsoluteButtonUp(button) },
        onTrackpadTap = { viewModel.sendTrackpadTap() },
        onTrackpadDrag = { dx, dy, w, h ->
            viewModel.sendTrackpadDrag(dx, dy, w, h)
        },
        onRightClick = { x, y -> viewModel.sendRightClick(x, y) },
        onMouseScroll = viewModel::sendMouseScroll,
        onTouchScroll = viewModel::sendMouseScroll,
        onViewportTransform = { zoom, panX, panY ->
            viewModel.updateViewportTransform(zoom, panX, panY)
        },
        openingFocus = { focusedWindowFraction(viewModel.companionState.value.companionSnapshot) },
        onPhysicalKeyDown = onPhysicalKeyDown,
        pictureOnly = pictureOnly,
        hardwareInput =
        Modifier.sessionHardwareInput(
            enabled = remoteInputEnabled,
            viewModel = viewModel,
        ),
        modifier = modifier,
    )
}
