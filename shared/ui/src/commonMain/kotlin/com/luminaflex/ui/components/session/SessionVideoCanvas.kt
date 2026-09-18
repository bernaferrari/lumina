package com.luminaflex.ui.components.session

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.ConnectionStatus
import com.luminaflex.domain.model.RemotePointerMode
import com.luminaflex.domain.model.ViewportPreset
import com.luminaflex.engine.protocol.CollaboratorCursor
import com.luminaflex.engine.protocol.VideoFrame
import com.luminaflex.ui.components.LuminaLoadingIndicator
import com.luminaflex.ui.components.NotSharingIllustration
import com.luminaflex.ui.platform.LuminaHapticType
import com.luminaflex.ui.platform.rememberLuminaHaptics
import com.luminaflex.ui.platform.sessionHardwareInput
import com.luminaflex.ui.platform.supportsTabletViewportGestures
import com.luminaflex.ui.platform.usesGpuVideoSurface
import com.luminaflex.ui.render.GpuVideoSurface
import com.luminaflex.ui.render.VideoFrameRenderer
import com.luminaflex.ui.screens.connectingMessage
import com.luminaflex.ui.screens.luminaSpringViewportGestures
import com.luminaflex.ui.theme.LocalLuminaExpressiveTokens
import com.luminaflex.ui.viewmodel.SessionUiState
import com.luminaflex.ui.viewmodel.SessionViewModel
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

/**
 * Session video surface: subscribes to the frame flow, renders each frame to a
 * [Canvas] (or GPU surface), routes pointer input through [SessionGestureHandler]
 * math, and paints collaborator/trackpad cursors. Extracted verbatim from
 * [com.luminaflex.ui.screens.SessionScreen]; [SessionVideoRegion] is the wiring
 * entry point used by the screen.
 */
@Composable
internal fun RemoteDesktopCanvas(
    frameFlow: StateFlow<VideoFrame?>,
    viewportPreset: ViewportPreset,
    smoothScaling: Boolean = true,
    viewportZoom: Float = 1f,
    viewportPanX: Float = 0f,
    viewportPanY: Float = 0f,
    collaboratorCursors: List<CollaboratorCursor> = emptyList(),
    connectionStatus: ConnectionStatus,
    remoteInputEnabled: Boolean = false,
    pointerMode: RemotePointerMode = RemotePointerMode.TRACKPAD,
    trackpadCursorX: Float = 0.5f,
    trackpadCursorY: Float = 0.5f,
    collaborationPointerEnabled: Boolean = false,
    onPointerMove: (Float, Float, Boolean) -> Unit = { _, _, _ -> },
    onAbsoluteTap: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteMove: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteDragStart: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteDragEnd: () -> Unit = {},
    onTrackpadTap: () -> Unit = {},
    onTrackpadDrag: (Float, Float, Float, Float) -> Unit = { _, _, _, _ -> },
    onRightClick: (Float, Float) -> Unit = { _, _ -> },
    onMouseScroll: (Int, Int) -> Unit = { _, _ -> },
    onViewportTransform: (Float, Float, Float) -> Unit = { _, _, _ -> },
    hardwareInput: Modifier = Modifier,
    modifier: Modifier = Modifier,
) {
    // Only this composable subscribes to frameFlow, so a new frame (up to 60fps)
    // recomposes ONLY the canvas — never the toolbar/status/input handlers in
    // SessionScreen, which observe SessionUiState (no longer carries the frame).
    val frame = frameFlow.collectAsState().value
    val renderer = remember { VideoFrameRenderer() }
    val imageBitmap =
        remember(frame?.timestampUs) {
            frame?.takeUnless { usesGpuVideoSurface && it.data.isEmpty() }?.let { renderer.render(it) }
        }
    val gpuSurfaceFrame = frame != null && usesGpuVideoSurface && frame.data.isEmpty()
    val phoneFrame = !viewportPreset.isFull
    val tokens = LocalLuminaExpressiveTokens.current
    val transformModifier =
        if (supportsTabletViewportGestures && viewportZoom > 1f) {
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
            .then(hardwareInput)
            // Letterboxing belongs to the active host/app theme, rather than a
            // fixed black canvas that fights Omarchy's background color.
            .background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.Center,
    ) {
        if ((imageBitmap != null || gpuSurfaceFrame) && frame != null) {
            val streamModifier =
                if (phoneFrame) {
                    Modifier
                        .width(viewportPreset.widthDp.dp)
                        .height(viewportPreset.heightDp.dp)
                } else {
                    Modifier
                        .fillMaxWidth()
                        .aspectRatio(frame.width.toFloat() / frame.height.toFloat().coerceAtLeast(1f))
                }

            if (phoneFrame) {
                Surface(
                    modifier = streamModifier,
                    shape = RoundedCornerShape(32.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(2.dp, MaterialTheme.colorScheme.outlineVariant),
                    shadowElevation = 12.dp,
                    tonalElevation = 2.dp,
                ) {
                    SessionVideoLayer(
                        frame = frame,
                        imageBitmap = imageBitmap,
                        gpuSurface = gpuSurfaceFrame,
                        frameWidth = frame.width,
                        frameHeight = frame.height,
                        smoothScaling = smoothScaling,
                        viewportZoom = viewportZoom,
                        viewportPanX = viewportPanX,
                        viewportPanY = viewportPanY,
                        collaboratorCursors = collaboratorCursors,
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
                        onAbsoluteDragStart = onAbsoluteDragStart,
                        onAbsoluteDragEnd = onAbsoluteDragEnd,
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
                    frame = frame,
                    imageBitmap = imageBitmap,
                    gpuSurface = gpuSurfaceFrame,
                    frameWidth = frame.width,
                    frameHeight = frame.height,
                    smoothScaling = smoothScaling,
                    viewportZoom = viewportZoom,
                    viewportPanX = viewportPanX,
                    viewportPanY = viewportPanY,
                    collaboratorCursors = collaboratorCursors,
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
                    onAbsoluteDragStart = onAbsoluteDragStart,
                    onAbsoluteDragEnd = onAbsoluteDragEnd,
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
                    text = connectingMessage(connectionStatus, frame != null),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "Controls appear at the bottom once you're in",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun SessionVideoLayer(
    frame: VideoFrame,
    imageBitmap: ImageBitmap?,
    gpuSurface: Boolean,
    frameWidth: Int,
    frameHeight: Int,
    smoothScaling: Boolean,
    viewportZoom: Float,
    viewportPanX: Float,
    viewportPanY: Float,
    collaboratorCursors: List<CollaboratorCursor>,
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
    onAbsoluteDragStart: (Float, Float) -> Unit,
    onAbsoluteDragEnd: () -> Unit,
    onTrackpadTap: () -> Unit,
    onTrackpadDrag: (Float, Float, Float, Float) -> Unit,
    onRightClick: (Float, Float) -> Unit,
    onMouseScroll: (Int, Int) -> Unit,
    onViewportTransform: (Float, Float, Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier) {
        if (gpuSurface) {
            GpuVideoSurface(
                width = frame.width,
                height = frame.height,
                modifier = Modifier.fillMaxSize(),
                viewportZoom = viewportZoom,
                viewportPanX = viewportPanX,
                viewportPanY = viewportPanY,
            )
        }
        if (imageBitmap != null) {
            VideoFrameCanvas(
                bitmap = imageBitmap,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                smoothScaling = smoothScaling,
                viewportZoom = viewportZoom,
                viewportPanX = viewportPanX,
                viewportPanY = viewportPanY,
                collaboratorCursors = collaboratorCursors,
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
                onAbsoluteDragStart = onAbsoluteDragStart,
                onAbsoluteDragEnd = onAbsoluteDragEnd,
                onTrackpadTap = onTrackpadTap,
                onTrackpadDrag = onTrackpadDrag,
                onRightClick = onRightClick,
                onMouseScroll = onMouseScroll,
                onViewportTransform = onViewportTransform,
                modifier = Modifier.fillMaxSize(),
            )
        } else if (gpuSurface) {
            VideoFrameCanvas(
                bitmap = null,
                frameWidth = frameWidth,
                frameHeight = frameHeight,
                smoothScaling = smoothScaling,
                viewportZoom = viewportZoom,
                viewportPanX = viewportPanX,
                viewportPanY = viewportPanY,
                collaboratorCursors = collaboratorCursors,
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
                onAbsoluteDragStart = onAbsoluteDragStart,
                onAbsoluteDragEnd = onAbsoluteDragEnd,
                onTrackpadTap = onTrackpadTap,
                onTrackpadDrag = onTrackpadDrag,
                onRightClick = onRightClick,
                onMouseScroll = onMouseScroll,
                onViewportTransform = onViewportTransform,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun VideoFrameCanvas(
    bitmap: ImageBitmap?,
    frameWidth: Int,
    frameHeight: Int,
    smoothScaling: Boolean = true,
    viewportZoom: Float = 1f,
    viewportPanX: Float = 0f,
    viewportPanY: Float = 0f,
    collaboratorCursors: List<CollaboratorCursor> = emptyList(),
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
    onAbsoluteDragStart: (Float, Float) -> Unit = { _, _ -> },
    onAbsoluteDragEnd: () -> Unit = {},
    onTrackpadTap: () -> Unit = {},
    onTrackpadDrag: (Float, Float, Float, Float) -> Unit = { _, _, _, _ -> },
    onRightClick: (Float, Float) -> Unit = { _, _ -> },
    onMouseScroll: (Int, Int) -> Unit = { _, _ -> },
    onViewportTransform: (Float, Float, Float) -> Unit = { _, _, _ -> },
    modifier: Modifier = Modifier,
) {
    val haptics = rememberLuminaHaptics()

    Canvas(
        modifier =
        modifier
            .luminaSpringViewportGestures(
                enabled = supportsTabletViewportGestures && remoteInputEnabled,
                initialZoom = viewportZoom,
                initialPanX = viewportPanX,
                initialPanY = viewportPanY,
                haptics = haptics,
                onViewportTransform = onViewportTransform,
            ).pointerInput(
                frameWidth,
                frameHeight,
                remoteInputEnabled,
                collaborationPointerEnabled,
                pointerMode,
            ) {
                if (!remoteInputEnabled && !collaborationPointerEnabled) return@pointerInput

                val canvasSize = { Size(size.width.toFloat(), size.height.toFloat()) }
                val canvasWidth = size.width.toFloat()
                val canvasHeight = size.height.toFloat()

                when {
                    remoteInputEnabled && pointerMode == RemotePointerMode.ABSOLUTE -> {
                        detectTapGestures(
                            onLongPress = { offset ->
                                val (x, y) = mapToFrame(offset.x, offset.y, canvasSize(), frameWidth, frameHeight)
                                haptics.perform(LuminaHapticType.LongPress)
                                onRightClick(x, y)
                            },
                        ) { offset ->
                            val (x, y) = mapToFrame(offset.x, offset.y, canvasSize(), frameWidth, frameHeight)
                            haptics.perform(LuminaHapticType.Tap)
                            onAbsoluteTap(x, y)
                        }
                        detectDragGestures(
                            onDragStart = { offset ->
                                val (x, y) = mapToFrame(offset.x, offset.y, canvasSize(), frameWidth, frameHeight)
                                if (collaborationPointerEnabled) onPointerMove(x, y, true)
                                onAbsoluteDragStart(x, y)
                            },
                            onDrag = { change, _ ->
                                change.consume()
                                val (x, y) =
                                    mapToFrame(
                                        change.position.x,
                                        change.position.y,
                                        canvasSize(),
                                        frameWidth,
                                        frameHeight,
                                    )
                                if (collaborationPointerEnabled) onPointerMove(x, y, true)
                                onAbsoluteMove(x, y)
                            },
                            onDragEnd = {
                                onAbsoluteDragEnd()
                                if (collaborationPointerEnabled) onPointerMove(0f, 0f, false)
                            },
                        )
                    }
                    remoteInputEnabled && pointerMode == RemotePointerMode.TRACKPAD -> {
                        detectTapGestures(
                            onLongPress = { offset ->
                                val (x, y) = mapToFrame(offset.x, offset.y, canvasSize(), frameWidth, frameHeight)
                                haptics.perform(LuminaHapticType.LongPress)
                                onRightClick(x, y)
                            },
                            onTap = {
                                haptics.perform(LuminaHapticType.Tap)
                                onTrackpadTap()
                            },
                        )
                        detectDragGestures(
                            onDragStart = { offset ->
                                val (x, y) = mapToFrame(offset.x, offset.y, canvasSize(), frameWidth, frameHeight)
                                if (supportsTabletViewportGestures) haptics.perform(LuminaHapticType.EdgePan)
                                if (collaborationPointerEnabled) onPointerMove(x, y, true)
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                if (supportsTabletViewportGestures) {
                                    val (scrollX, scrollY) = computeTrackpadScroll(dragAmount.x, dragAmount.y)
                                    if (scrollX != 0 || scrollY != 0) {
                                        onMouseScroll(scrollX, scrollY)
                                    }
                                } else {
                                    onTrackpadDrag(dragAmount.x, dragAmount.y, canvasWidth, canvasHeight)
                                }
                                if (collaborationPointerEnabled) {
                                    val (x, y) =
                                        mapToFrame(
                                            change.position.x,
                                            change.position.y,
                                            canvasSize(),
                                            frameWidth,
                                            frameHeight,
                                        )
                                    onPointerMove(x, y, true)
                                }
                            },
                            onDragEnd = {
                                if (collaborationPointerEnabled) onPointerMove(0f, 0f, false)
                            },
                        )
                    }
                    collaborationPointerEnabled -> {
                        detectDragGestures(
                            onDragStart = { offset ->
                                val (x, y) = mapToFrame(offset.x, offset.y, canvasSize(), frameWidth, frameHeight)
                                onPointerMove(x, y, true)
                            },
                            onDrag = { change, _ ->
                                change.consume()
                                val (x, y) =
                                    mapToFrame(
                                        change.position.x,
                                        change.position.y,
                                        canvasSize(),
                                        frameWidth,
                                        frameHeight,
                                    )
                                onPointerMove(x, y, true)
                            },
                            onDragEnd = { onPointerMove(0f, 0f, false) },
                        )
                    }
                }
            },
    ) {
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
        if (remoteInputEnabled && pointerMode == RemotePointerMode.TRACKPAD) {
            val cx = offsetX + trackpadCursorX * drawWidth
            val cy = offsetY + trackpadCursorY * drawHeight
            drawCircle(
                color = trackpadCursorColor.copy(alpha = 0.35f),
                radius = 16f,
                center = Offset(cx, cy),
            )
            drawCircle(
                color = trackpadCursorColor,
                radius = 8f,
                center = Offset(cx, cy),
            )
            drawCircle(
                color = Color.White,
                radius = 3f,
                center = Offset(cx, cy),
            )
        }
        collaboratorCursors.filter { it.active }.forEach { cursor ->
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
 * Wiring entry point for the session screen: derives the input-enabled flag
 * from [state] and forwards every pointer/viewport callback to [viewModel].
 */
@Composable
internal fun SessionVideoRegion(state: SessionUiState, viewModel: SessionViewModel, modifier: Modifier = Modifier) {
    val remoteInputEnabled =
        state.connectionStatus == ConnectionStatus.CONNECTED &&
            !state.watchOnlyMode
    RemoteDesktopCanvas(
        frameFlow = viewModel.frameFlow,
        viewportPreset = state.viewportPreset,
        smoothScaling = state.smoothScaling,
        viewportZoom = state.viewportZoom,
        viewportPanX = state.viewportPanX,
        viewportPanY = state.viewportPanY,
        collaboratorCursors = state.collaboratorCursors.values.toList(),
        connectionStatus = state.connectionStatus,
        remoteInputEnabled = remoteInputEnabled,
        pointerMode = state.pointerMode,
        trackpadCursorX = state.trackpadCursorX,
        trackpadCursorY = state.trackpadCursorY,
        collaborationPointerEnabled =
        state.collaborationEnabled &&
            state.connectionStatus == ConnectionStatus.CONNECTED,
        onPointerMove = { x, y, active -> viewModel.reportCursor(x, y, active) },
        onAbsoluteTap = { x, y -> viewModel.sendAbsoluteTap(x, y) },
        onAbsoluteMove = { x, y -> viewModel.sendAbsoluteMove(x, y) },
        onAbsoluteDragStart = { x, y -> viewModel.sendAbsoluteDragStart(x, y) },
        onAbsoluteDragEnd = { viewModel.sendAbsoluteDragEnd() },
        onTrackpadTap = { viewModel.sendTrackpadTap() },
        onTrackpadDrag = { dx, dy, w, h ->
            viewModel.sendTrackpadDrag(dx, dy, w, h)
        },
        onRightClick = { x, y -> viewModel.sendRightClick(x, y) },
        onMouseScroll = { dx, dy -> viewModel.sendMouseScroll(dx, dy) },
        onViewportTransform = { zoom, panX, panY ->
            viewModel.updateViewportTransform(zoom, panX, panY)
        },
        hardwareInput =
        Modifier.sessionHardwareInput(
            enabled = remoteInputEnabled,
            reverseScroll = state.reverseScroll,
            viewModel = viewModel,
        ),
        modifier = modifier,
    )
}
