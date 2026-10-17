package com.lumina.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.RemotePointerMode
import com.lumina.domain.model.ViewportPreset
import com.lumina.domain.security.allowsInput
import com.lumina.engine.protocol.CollaboratorCursor
import com.lumina.engine.protocol.PixelFormat
import com.lumina.engine.protocol.VideoFrame
import com.lumina.ui.components.LuminaLoadingIndicator
import com.lumina.ui.components.NotSharingIllustration
import com.lumina.ui.platform.LuminaHapticFeedback
import com.lumina.ui.platform.LuminaHapticType
import com.lumina.ui.platform.NoOpLuminaHaptics
import com.lumina.ui.platform.prefersOnScreenKeyboard
import com.lumina.ui.platform.rememberLuminaHaptics
import com.lumina.ui.platform.sessionHardwareInput
import com.lumina.ui.platform.supportsPinchZoomViewport
import com.lumina.ui.platform.supportsTabletViewportGestures
import com.lumina.ui.platform.usesGpuVideoSurface
import com.lumina.ui.render.GpuVideoSurface
import com.lumina.ui.render.RenderedVideoFrame
import com.lumina.ui.render.VideoFrameRenderer
import com.lumina.ui.res.*
import com.lumina.ui.screens.connectingMessage
import com.lumina.ui.screens.luminaSpringViewportGestures
import com.lumina.ui.theme.LocalLuminaExpressiveTokens
import com.lumina.ui.viewmodel.SessionViewModel
import com.lumina.ui.viewmodel.session.FittedViewportTransform
import com.lumina.ui.viewmodel.session.SessionViewportTransform
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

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
    onViewportTransform: (Float, Float, Float) -> Unit = { _, _, _ -> },
    hardwareInput: Modifier = Modifier,
    /** Observes physical typing on the focused surface, separately from local keycap dispatch. */
    onPhysicalKeyDown: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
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
    val transformModifier =
        if (supportsPinchZoomViewport && viewportZoom > 1f) {
            Modifier.graphicsLayer {
                scaleX = viewportZoom
                scaleY = viewportZoom
                translationX = viewportPanX
                translationY = viewportPanY
            }
        } else {
            Modifier
        }

    Box(
        modifier =
        modifier
            .then(physicalTypingObserver)
            .then(hardwareInput)
            .semantics {
                contentDescription = localizedRemoteDesktopVideo
                stateDescription = sessionVideoStateDescription(
                    connectionStatus = connectionStatus,
                    remoteInputEnabled = remoteInputEnabled,
                    pointerMode = pointerMode,
                    hasFrame = hasFrame.value,
                )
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
                        onTrackpadDrag = onTrackpadDrag,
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
                haptics = viewportHaptics,
                onViewportTransform = onViewportTransform,
                // In trackpad mode the camera follows the remote cursor while zoomed.
                follow = if (pointerMode == RemotePointerMode.TRACKPAD) Offset(trackpadCursorX, trackpadCursorY) else null,
                frameWidth = frameSize.value?.first ?: 0,
                frameHeight = frameSize.value?.second ?: 0,
            ),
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
                    shape = RoundedCornerShape(4.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(2.dp, MaterialTheme.colorScheme.outlineVariant),

                ) {
                    SessionVideoLayer(
                        frameState = frameState,
                        frameCache = frameCache,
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
                    text = "Controls float over the video once connected.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

internal fun sessionVideoStateDescription(
    connectionStatus: ConnectionStatus,
    remoteInputEnabled: Boolean,
    pointerMode: RemotePointerMode,
    hasFrame: Boolean,
): String = when (connectionStatus) {
    ConnectionStatus.DISCONNECTED -> "Unavailable: Session is disconnected."
    ConnectionStatus.CONNECTING, ConnectionStatus.NEGOTIATING -> "Connecting to the remote desktop."
    ConnectionStatus.RECONNECTING -> "Reconnecting to the remote desktop."
    ConnectionStatus.ERROR -> "Unavailable: The remote desktop connection has an error."
    ConnectionStatus.CONNECTED -> when {
        !hasFrame -> "Connected; waiting for the first video frame."
        !remoteInputEnabled -> "View-only remote desktop. Remote input is disabled."
        pointerMode == RemotePointerMode.ABSOLUTE -> "Interactive remote desktop. Direct touch input is enabled."
        else -> "Interactive remote desktop. Trackpad input is enabled."
    }
}

@Composable
private fun SessionVideoLayer(
    frameState: State<VideoFrame?>,
    frameCache: DrawPhaseFrameCache,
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
                )
            }
        }
        // One canvas in every mode: with the GPU surface active the renderer
        // yields no bitmap (empty frame data) and only the cursors paint.
        VideoFrameCanvas(
            frameState = frameState,
            frameCache = frameCache,
            frameWidth = frameWidth,
            frameHeight = frameHeight,
            smoothScaling = smoothScaling,
            viewportZoom = viewportZoom,
            viewportPanX = viewportPanX,
            viewportPanY = viewportPanY,
            collaboratorCursorFlow = collaboratorCursorFlow,
            remoteCursorFlow = remoteCursorFlow,
            remoteInputEnabled = remoteInputEnabled,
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

@Composable
private fun VideoFrameCanvas(
    frameState: State<VideoFrame?>,
    frameCache: DrawPhaseFrameCache,
    frameWidth: Int,
    frameHeight: Int,
    smoothScaling: Boolean = true,
    viewportZoom: Float = 1f,
    viewportPanX: Float = 0f,
    viewportPanY: Float = 0f,
    collaboratorCursorFlow: StateFlow<List<CollaboratorCursor>>,
    remoteCursorFlow: StateFlow<com.lumina.engine.protocol.RemoteCursor?> = EmptyRemoteCursorFlow,
    remoteInputEnabled: Boolean,
    pointerMode: RemotePointerMode,
    trackpadCursorX: Float,
    trackpadCursorY: Float,
    collaborationPointerEnabled: Boolean,
    cursorColor: Color,
    trackpadCursorColor: Color,
    onPointerMove: (Float, Float, Boolean) -> Unit = { _, _, _ -> },
    onAbsoluteTap: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteMove: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteButtonDown: (Float, Float, Int) -> Unit = { _, _, _ -> },
    onAbsoluteButtonUp: (Int) -> Unit = {},
    onTrackpadTap: () -> Unit = {},
    onTrackpadDrag: (Float, Float, Float, Float) -> Unit = { _, _, _, _ -> },
    onRightClick: (Float, Float) -> Unit = { _, _ -> },
    onMouseScroll: (Int, Int) -> Unit = { _, _ -> },
    onViewportTransform: (Float, Float, Float) -> Unit = { _, _, _ -> },
    modifier: Modifier = Modifier,
) {
    val haptics = rememberLuminaHaptics()
    val cursorVisibility = remember { CursorImageVisibility() }

    Canvas(
        modifier =
        modifier
            .remoteCursorPresentation(
                remoteCursorFlow,
                frameWidth,
                frameHeight,
                remoteInputEnabled,
                pinnedPosition = if (pointerMode == RemotePointerMode.TRACKPAD && prefersOnScreenKeyboard) {
                    Offset(trackpadCursorX, trackpadCursorY)
                } else {
                    null
                },
                zoom = viewportZoom,
            )
            // The native pointer arbiter must see one-finger movement before the
            // viewport transform detector consumes it as a pan. It cancels
            // without consuming when a second pointer arrives, leaving pinch
            // and two-finger viewport gestures to the following modifier.
            .sessionVideoCanvasGestures(
                frameWidth,
                frameHeight,
                // On a touch screen in trackpad mode the whole video area takes these instead.
                remoteInputEnabled && !(pointerMode == RemotePointerMode.TRACKPAD && prefersOnScreenKeyboard),
                collaborationPointerEnabled && !(pointerMode == RemotePointerMode.TRACKPAD && prefersOnScreenKeyboard),
                pointerMode,
                haptics = haptics,
                supportsTabletGestures = supportsTabletViewportGestures,
                onPointerMove = onPointerMove,
                onAbsoluteTap = onAbsoluteTap,
                onAbsoluteMove = onAbsoluteMove,
                onAbsoluteButtonDown = onAbsoluteButtonDown,
                onAbsoluteButtonUp = onAbsoluteButtonUp,
                onTrackpadTap = onTrackpadTap,
                onTrackpadDrag = onTrackpadDrag,
                onRightClick = onRightClick,
                onMouseScroll = onMouseScroll,
            ),
    ) {
        // Draw-phase reads: reading snapshot state here re-executes only this
        // draw scope — a new frame or cursor move invalidates the draw phase,
        // never composition, layout, or the pointer-input coroutines above.
        val bitmap = frameCache.bitmapFor(frameState.value)
        val scale = minOf(size.width / frameWidth, size.height / frameHeight)
        val drawWidth = frameWidth * scale
        val drawHeight = frameHeight * scale
        val offsetX = (size.width - drawWidth) / 2f
        val offsetY = (size.height - drawHeight) / 2f
        bitmap?.let { image ->
            drawImage(
                image = image,
                dstOffset = IntOffset(offsetX.roundToInt(), offsetY.roundToInt()),
                dstSize = IntSize(drawWidth.roundToInt(), drawHeight.roundToInt()),
                filterQuality = if (smoothScaling) FilterQuality.High else FilterQuality.None,
            )
        }
        if (remoteInputEnabled &&
            pointerMode == RemotePointerMode.TRACKPAD &&
            prefersOnScreenKeyboard &&
            !cursorVisibility.hasVisibleImage(remoteCursorFlow.value?.shape)
        ) {
            val cx = offsetX + trackpadCursorX * drawWidth
            val cy = offsetY + trackpadCursorY * drawHeight
            // Desktop-sized: a real pointer is about 23 desktop pixels tall, so the arrow
            // scales with the picture rather than being a fixed size on the phone.
            drawPointerArrow(
                Offset(cx, cy),
                pixelsPerDesktopPixel =
                drawWidth / frameWidth.coerceAtLeast(1) / viewportZoom.coerceAtLeast(1f),
            )
        }
        collaboratorCursorFlow.value.filter { it.active }.forEach { cursor ->
            val cx = offsetX + cursor.x * drawWidth
            val cy = offsetY + cursor.y * drawHeight
            drawCircle(
                color = cursorColor,
                radius = 9f,
                center = Offset(cx, cy),
            )
            drawCircle(
                color = Color.White,
                radius = 3f,
                center = Offset(cx, cy),
            )
        }
    }
}

/**
 * Draw-phase render cache for [VideoFrameCanvas]. Both new frames and cursor
 * updates invalidate the Canvas draw scope; successful frames skip pixel uploads
 * on cursor-only redraws. Failed uploads keep compatible pixels and retry on
 * the next draw, while owner/layout changes discard the previous image.
 */
internal class DrawPhaseFrameCache(private val render: (VideoFrame) -> RenderedVideoFrame?) {
    private var cachedNoticeKey: FrameRenderKey? = null
    private var cachedPixelKey: FrameRenderKey? = null
    private var cachedBitmap: ImageBitmap? = null

    fun bitmapFor(frame: VideoFrame?): ImageBitmap? {
        if (frame == null) {
            cachedNoticeKey = null
            cachedPixelKey = null
            cachedBitmap = null
            return null
        }
        val key = FrameRenderKey(frame.nativeSessionGeneration, frame.width, frame.height, frame.format, frame.stride, frame.timestampUs)
        // An impossible packed row is rejected before a layout change can evict
        // visible pixels. Only this owner's matching image geometry/format may
        // survive; valid stride changes still take the strict layout path below.
        if (key.hasMalformedPackedStride()) {
            if (cachedPixelKey?.sameImageAs(key) != true) {
                cachedNoticeKey = null
                cachedPixelKey = null
                cachedBitmap = null
            }
            return cachedBitmap
        }
        // Redrawing the same notice needs no upload. A later native notice for
        // pixels already copied also needs none; lower wall-clock PTS may be a
        // real new frame and must never be treated as stale merely by ordering.
        if (key == cachedNoticeKey ||
            (frame.data.isEmpty() && frame.nativeSessionGeneration > 0 && key == cachedPixelKey)
        ) {
            return cachedBitmap
        }
        if (cachedPixelKey?.compatibleWith(key) == false) {
            cachedNoticeKey = null
            cachedPixelKey = null
            cachedBitmap = null
        }
        render(frame)?.let { rendered ->
            cachedNoticeKey = key
            cachedPixelKey = key.copy(timestampUs = rendered.timestampUs)
            cachedBitmap = rendered.bitmap
        }
        return cachedBitmap
    }

    private data class FrameRenderKey(
        val owner: Long,
        val width: Int,
        val height: Int,
        val format: PixelFormat,
        val stride: Int,
        val timestampUs: Long,
    ) {
        fun sameImageAs(other: FrameRenderKey) =
            owner == other.owner && width == other.width && height == other.height && format == other.format

        fun compatibleWith(other: FrameRenderKey) = sameImageAs(other) && stride == other.stride

        fun hasMalformedPackedStride() =
            (format == PixelFormat.RGBA || format == PixelFormat.BGRA) && width > 0 && stride.toLong() < width.toLong() * 4
    }
}

/**
 * Arbitrate every interaction from one pointer-input coroutine. Tap and drag
 * detectors are both suspending gesture loops, so placing them sequentially
 * makes the second detector unreachable. This state machine decides tap,
 * long-press, drag, or cancellation from the same pointer stream and owns all
 * release cleanup.
 */
internal fun Modifier.sessionVideoCanvasGestures(
    frameWidth: Int,
    frameHeight: Int,
    remoteInputEnabled: Boolean,
    collaborationPointerEnabled: Boolean,
    pointerMode: RemotePointerMode,
    haptics: LuminaHapticFeedback = NoOpLuminaHaptics,
    supportsTabletGestures: Boolean = supportsTabletViewportGestures,
    onPointerMove: (Float, Float, Boolean) -> Unit = { _, _, _ -> },
    onAbsoluteTap: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteMove: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteButtonDown: (Float, Float, Int) -> Unit = { _, _, _ -> },
    onAbsoluteButtonUp: (Int) -> Unit = {},
    onTrackpadTap: () -> Unit = {},
    onTrackpadDrag: (Float, Float, Float, Float) -> Unit = { _, _, _, _ -> },
    onRightClick: (Float, Float) -> Unit = { _, _ -> },
    onMouseScroll: (Int, Int) -> Unit = { _, _ -> },
): Modifier = composed {
    // The pointer coroutine survives ordinary recomposition. Keep the callbacks
    // current without restarting an in-flight gesture; behavior keys below still
    // restart it when the input mode or surface capability actually changes.
    val currentHaptics by rememberUpdatedState(haptics)
    val currentOnPointerMove by rememberUpdatedState(onPointerMove)
    val currentOnAbsoluteTap by rememberUpdatedState(onAbsoluteTap)
    val currentOnAbsoluteMove by rememberUpdatedState(onAbsoluteMove)
    val currentOnAbsoluteButtonDown by rememberUpdatedState(onAbsoluteButtonDown)
    val currentOnAbsoluteButtonUp by rememberUpdatedState(onAbsoluteButtonUp)
    val currentOnTrackpadTap by rememberUpdatedState(onTrackpadTap)
    val currentOnTrackpadDrag by rememberUpdatedState(onTrackpadDrag)
    val currentOnRightClick by rememberUpdatedState(onRightClick)
    val currentOnMouseScroll by rememberUpdatedState(onMouseScroll)

    sessionVideoMouseInput(
        frameWidth,
        frameHeight,
        remoteInputEnabled,
        currentOnAbsoluteMove,
        currentOnAbsoluteButtonDown,
        currentOnAbsoluteButtonUp,
        onPointerMove = { x, y, active -> if (collaborationPointerEnabled) currentOnPointerMove(x, y, active) },
    ).pointerInput(
        frameWidth,
        frameHeight,
        remoteInputEnabled,
        collaborationPointerEnabled,
        pointerMode,
        supportsTabletGestures,
    ) {
        if (!remoteInputEnabled && !collaborationPointerEnabled) return@pointerInput

        val touchMode =
            when {
                remoteInputEnabled && pointerMode == RemotePointerMode.ABSOLUTE -> SessionCanvasGestureMode.ABSOLUTE
                remoteInputEnabled && pointerMode == RemotePointerMode.TRACKPAD -> SessionCanvasGestureMode.TRACKPAD
                collaborationPointerEnabled -> SessionCanvasGestureMode.COLLABORATION
                else -> return@pointerInput
            }
        val mode = touchMode

        var absoluteDragActive = false
        var collaborationPointerActive = false

        fun map(position: Offset): Pair<Float, Float> =
            mapToFrame(position.x, position.y, Size(size.width.toFloat(), size.height.toFloat()), frameWidth, frameHeight)

        fun releaseActiveInput() {
            if (absoluteDragActive) {
                absoluteDragActive = false
                currentOnAbsoluteButtonUp(0)
            }
            if (collaborationPointerActive) {
                collaborationPointerActive = false
                currentOnPointerMove(0f, 0f, false)
            }
        }

        fun startDrag(position: Offset) {
            val (x, y) = map(position)
            when (mode) {
                SessionCanvasGestureMode.ABSOLUTE -> {
                    absoluteDragActive = true
                    if (collaborationPointerEnabled) {
                        collaborationPointerActive = true
                        currentOnPointerMove(x, y, true)
                    }
                    currentOnAbsoluteButtonDown(x, y, 0)
                }
                SessionCanvasGestureMode.TRACKPAD -> {
                    if (supportsTabletGestures) currentHaptics.perform(LuminaHapticType.EdgePan)
                    if (collaborationPointerEnabled) {
                        collaborationPointerActive = true
                        currentOnPointerMove(x, y, true)
                    }
                }
                SessionCanvasGestureMode.COLLABORATION -> {
                    collaborationPointerActive = true
                    currentOnPointerMove(x, y, true)
                }
            }
        }

        fun updateDrag(position: Offset, delta: Offset) {
            val (x, y) = map(position)
            when (mode) {
                SessionCanvasGestureMode.ABSOLUTE -> {
                    if (collaborationPointerEnabled) currentOnPointerMove(x, y, true)
                    currentOnAbsoluteMove(x, y)
                }
                SessionCanvasGestureMode.TRACKPAD -> {
                    if (supportsTabletGestures) {
                        val (scrollX, scrollY) = computeTrackpadScroll(delta.x, delta.y)
                        if (scrollX != 0 || scrollY != 0) currentOnMouseScroll(scrollX, scrollY)
                    } else {
                        currentOnTrackpadDrag(delta.x, delta.y, size.width.toFloat(), size.height.toFloat())
                    }
                    if (collaborationPointerEnabled) currentOnPointerMove(x, y, true)
                }
                SessionCanvasGestureMode.COLLABORATION -> currentOnPointerMove(x, y, true)
            }
        }

        fun emitLongPress(position: Offset) {
            val (x, y) = map(position)
            currentHaptics.perform(LuminaHapticType.LongPress)
            currentOnRightClick(x, y)
        }

        try {
            awaitEachGesture {
                // This handler deliberately arbitrates against the viewport
                // detector and should observe a contact even if another pointer
                // modifier consumed its down event before this pass.
                val down = awaitFirstDown(
                    requireUnconsumed = false,
                    pass = PointerEventPass.Initial,
                )
                // The physical mouse modifier owns its buttons and motion.
                if (remoteInputEnabled && down.type == PointerType.Mouse) return@awaitEachGesture
                down.consume()

                var lastPosition = down.position
                var state = SessionCanvasGestureState.Pressed
                var lastUptimeMillis = down.uptimeMillis

                try {
                    while (true) {
                        val elapsedMillis = lastUptimeMillis - down.uptimeMillis
                        val remainingLongPressMillis =
                            viewConfiguration.longPressTimeoutMillis - elapsedMillis
                        val event =
                            if (state == SessionCanvasGestureState.Pressed && remainingLongPressMillis > 0L) {
                                withTimeoutOrNull(remainingLongPressMillis) {
                                    awaitPointerEvent(PointerEventPass.Initial)
                                }
                            } else {
                                awaitPointerEvent(PointerEventPass.Initial)
                            }

                        if (event == null) {
                            if (state == SessionCanvasGestureState.Pressed) {
                                state = SessionCanvasGestureState.LongPressed
                                if (mode != SessionCanvasGestureMode.COLLABORATION) {
                                    emitLongPress(down.position)
                                }
                            }
                            continue
                        }

                        lastUptimeMillis = event.changes.maxOfOrNull { it.uptimeMillis } ?: lastUptimeMillis
                        if (event.changes.any { it.isConsumed }) {
                            state = SessionCanvasGestureState.Cancelled
                            break
                        }
                        if (event.changes.count { it.pressed } > 1) {
                            // Pinch/viewport gestures own multi-pointer input. Do not
                            // turn their release into a click or a stuck drag.
                            state = SessionCanvasGestureState.Cancelled
                            break
                        }
                        if (event.changes.any { it.id != down.id }) {
                            state = SessionCanvasGestureState.Cancelled
                            break
                        }

                        val change = event.changes.firstOrNull { it.id == down.id }
                        if (change == null) {
                            state = SessionCanvasGestureState.Cancelled
                            break
                        }

                        val elapsedAtEvent = change.uptimeMillis - down.uptimeMillis
                        val distanceFromDown = (change.position - down.position).getDistance()
                        var startedDragging = false
                        if (state == SessionCanvasGestureState.Pressed) {
                            when {
                                distanceFromDown > viewConfiguration.touchSlop && change.pressed -> {
                                    state = SessionCanvasGestureState.Dragging
                                    startedDragging = true
                                    startDrag(change.position)
                                }
                                elapsedAtEvent >= viewConfiguration.longPressTimeoutMillis -> {
                                    if (mode != SessionCanvasGestureMode.COLLABORATION) {
                                        state = SessionCanvasGestureState.LongPressed
                                        emitLongPress(down.position)
                                    }
                                }
                            }
                        }

                        if (!change.pressed) {
                            if (state == SessionCanvasGestureState.Dragging && change.position != lastPosition) {
                                updateDrag(change.position, change.position - lastPosition)
                            }
                            event.changes.forEach { it.consume() }
                            break
                        }

                        if (state == SessionCanvasGestureState.Dragging && !startedDragging) {
                            updateDrag(change.position, change.position - lastPosition)
                        }
                        lastPosition = change.position
                        event.changes.forEach { it.consume() }
                    }

                    if (state == SessionCanvasGestureState.Pressed) {
                        when (mode) {
                            SessionCanvasGestureMode.ABSOLUTE -> {
                                val (x, y) = map(lastPosition)
                                currentHaptics.perform(LuminaHapticType.Tap)
                                currentOnAbsoluteTap(x, y)
                            }
                            SessionCanvasGestureMode.TRACKPAD -> {
                                currentHaptics.perform(LuminaHapticType.Tap)
                                currentOnTrackpadTap()
                            }
                            SessionCanvasGestureMode.COLLABORATION -> Unit
                        }
                    }
                } finally {
                    releaseActiveInput()
                }
            }
        } finally {
            releaseActiveInput()
        }
    }
}

private enum class SessionCanvasGestureMode {
    ABSOLUTE,
    TRACKPAD,
    COLLABORATION,
}

private enum class SessionCanvasGestureState {
    Pressed,
    Dragging,
    LongPressed,
    Cancelled,
}

/**
 * Wiring entry point for the session screen: derives the input-enabled flag
 * from [state] and forwards every pointer/viewport callback to [viewModel].
 */
@Composable
internal fun SessionVideoRegion(viewModel: SessionViewModel, modifier: Modifier = Modifier, onPhysicalKeyDown: (() -> Unit)? = null) {
    val connection by viewModel.connectionState.collectAsState()
    val input by viewModel.inputState.collectAsState()
    val display by viewModel.displayState.collectAsState()
    val media by viewModel.mediaState.collectAsState()
    val video by viewModel.videoState.collectAsState()
    val trackpadCursor by viewModel.trackpadCursorFlow.collectAsState()
    val remoteInputEnabled =
        connection.connectionStatus == ConnectionStatus.CONNECTED &&
            !input.watchOnlyMode &&
            input.permissions.allowsInput() &&
            (!connection.nativeVideoSession || video.nativeVideoEnabled)
    RemoteDesktopCanvas(
        frameFlow = viewModel.frameFlow,
        viewportPreset = display.viewportPreset,
        smoothScaling = display.smoothScaling,
        viewportTransform = viewModel.viewportTransformFlow,
        collaboratorCursorFlow = viewModel.collaboratorCursorFlow,
        remoteCursorFlow = viewModel.remoteCursorFlow,
        connectionStatus = connection.connectionStatus,
        remoteInputEnabled = remoteInputEnabled,
        pointerMode = input.pointerMode,
        trackpadCursorX = trackpadCursor.x,
        trackpadCursorY = trackpadCursor.y,
        collaborationPointerEnabled =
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
        onMouseScroll = { dx, dy -> viewModel.sendMouseScroll(dx, dy) },
        onViewportTransform = { zoom, panX, panY ->
            viewModel.updateViewportTransform(zoom, panX, panY)
        },
        onPhysicalKeyDown = onPhysicalKeyDown,
        hardwareInput =
        Modifier.sessionHardwareInput(
            enabled = remoteInputEnabled,
            viewModel = viewModel,
        ),
        modifier = modifier,
    )
}

/**
 * A plain arrow pointer for when the host sends no pointer image (the host normally sends
 * its real one): black with a white edge like most desktop cursors, sized like one, its tip
 * exactly on the point that a tap clicks.
 */
internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawPointerArrow(tip: Offset, pixelsPerDesktopPixel: Float) {
    // The path is 20 units tall; 1.15 desktop pixels per unit makes a 23px pointer.
    val k = (1.15f * pixelsPerDesktopPixel).coerceAtLeast(0.45.dp.toPx())
    val outline = androidx.compose.ui.graphics.Path().apply {
        moveTo(tip.x, tip.y)
        lineTo(tip.x, tip.y + 17f * k)
        lineTo(tip.x + 4.2f * k, tip.y + 13.2f * k)
        lineTo(tip.x + 7f * k, tip.y + 19.6f * k)
        lineTo(tip.x + 9.6f * k, tip.y + 18.5f * k)
        lineTo(tip.x + 6.9f * k, tip.y + 12.2f * k)
        lineTo(tip.x + 12.2f * k, tip.y + 12.2f * k)
        close()
    }
    // A soft shadow, then the white body and its dark outline.
    translate(left = 0.8f * k, top = 1.2f * k) { drawPath(outline, Color.Black.copy(alpha = 0.28f)) }
    drawPath(outline, Color(0xFF111111))
    drawPath(
        outline,
        Color.White,
        style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.2f * k, join = androidx.compose.ui.graphics.StrokeJoin.Round),
    )
}
