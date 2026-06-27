package com.luminaflex.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Transparent annotation overlay drawn over the remote stream. The viewer draws
 * with finger or mouse; each completed stroke is serialized to the JSON shape
 * expected by `send_whiteboard` (`Vec<WhiteboardPath>`) and forwarded via
 * [onSendPaths]. "Clear" emits a `clear` command and wipes the local canvas.
 *
 * Coordinates are normalized to `[0, 1]` so strokes render correctly at any size
 * and survive relay to other viewers with different viewports.
 *
 * @param active when false the overlay ignores input and draws nothing.
 * @param onSendPaths receives the JSON array of [WhiteboardPath] objects.
 */
@Composable
fun WhiteboardOverlay(
    active: Boolean,
    onSendPaths: (String) -> Unit,
    modifier: Modifier = Modifier,
    strokeColor: Color = Color(0xFFFF3B30),
    strokeWidth: Float = 6f,
) {
    if (!active) return
    val strokes: SnapshotStateList<List<Offset>> = remember { mutableStateListOf() }
    var current by remember { mutableStateOf<List<Offset>?>(null) }
    val colorArgb = (strokeColor.toArgb().toLong() and 0xFFFFFFFFL)

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val width = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val height = constraints.maxHeight.toFloat().coerceAtLeast(1f)

        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = { offset -> current = listOf(offset) },
                        onDrag = { change, _ ->
                            change.consume()
                            current = current?.plus(change.position)
                        },
                        onDragEnd = {
                            val points = current
                            current = null
                            if (points.isNullOrEmpty()) return@detectDragGestures
                            strokes.add(points)
                            onSendPaths(serializePaths(listOf(points), width, height, colorArgb, strokeWidth, clear = false))
                        },
                        onDragCancel = { current = null },
                    )
                },
        ) {
            strokes.forEach { stroke -> drawStroke(stroke, strokeColor, strokeWidth) }
            current?.let { stroke -> drawStroke(stroke, strokeColor, strokeWidth) }
        }
    }
}

/** Emit a clear command (host relays it; local canvas is wiped by the caller). */
fun whiteboardClearJson(): String =
    Json.encodeToString(listOf(WhiteboardPathJson(points = emptyList(), color = 0, width = 0f, clear = true)))

private fun serializePaths(
    paths: List<List<Offset>>,
    canvasWidth: Float,
    canvasHeight: Float,
    color: Long,
    width: Float,
    clear: Boolean,
): String {
    val mapped = paths.map { points ->
        WhiteboardPathJson(
            points = points.map { listOf(it.x / canvasWidth, it.y / canvasHeight) },
            color = color,
            width = width,
            clear = clear,
        )
    }
    return Json.encodeToString(mapped)
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawStroke(
    points: List<Offset>,
    color: Color,
    width: Float,
) {
    if (points.size < 2) return
    val path = Path()
    path.moveTo(points.first().x, points.first().y)
    points.drop(1).forEach { path.lineTo(it.x, it.y) }
    drawPath(
        path = path,
        color = color,
        style = Stroke(width = width, cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
}

@Serializable
private data class WhiteboardPathJson(
    val points: List<List<Float>>,
    val color: Long,
    val width: Float,
    val clear: Boolean,
)
