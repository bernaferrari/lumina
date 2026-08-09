package com.luminaflex.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.theme.LocalLuminaExpressiveTokens
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Lightweight Canvas-drawn empty-state glyphs. No image assets are required —
 * every shape is drawn with [DrawScope], so the illustrations scale crisply and
 * stay on-brand (LuminaPalette accents via [LocalLuminaExpressiveTokens]).
 *
 * Each glyph is a fixed-size [Canvas]; callers centre it and add surrounding
 * title/action copy as needed.
 */

/** "No devices found" — a radar / discovery dish with dashed concentric rings. */
@Composable
fun NoDevicesFoundIllustration(
    modifier: Modifier = Modifier,
    size: Dp = 132.dp,
    tint: Color = LocalLuminaExpressiveTokens.current.gradientPrimary,
) {
    Canvas(modifier = modifier.size(size)) {
        drawRadar(tint)
    }
}

/** "Connection failed" — two chain links broken apart with a spark at the seam. */
@Composable
fun ConnectionFailedIllustration(
    modifier: Modifier = Modifier,
    size: Dp = 120.dp,
    tint: Color = LocalLuminaExpressiveTokens.current.gradientPrimary,
    accent: Color = MaterialTheme.colorScheme.error,
) {
    Canvas(modifier = modifier.size(size)) {
        drawBrokenLink(tint = tint, accent = accent)
    }
}

/** "Not sharing" — a display with a diagonal slash through it. */
@Composable
fun NotSharingIllustration(
    modifier: Modifier = Modifier,
    size: Dp = 124.dp,
    tint: Color = LocalLuminaExpressiveTokens.current.gradientPrimary,
    slash: Color = MaterialTheme.colorScheme.error,
) {
    Canvas(modifier = modifier.size(size)) {
        drawScreenWithSlash(tint = tint, slashColor = slash)
    }
}

private fun DrawScope.drawRadar(tint: Color) {
    val center = Offset(size.width / 2f, size.height / 2f)
    val maxRadius = size.minDimension * 0.44f
    val dashEffect =
        PathEffect.dashPathEffect(
            intervals = floatArrayOf(maxRadius * 0.14f, maxRadius * 0.12f),
        )
    val ringStroke = size.minDimension * 0.018f
    listOf(1.0f, 0.68f, 0.38f).forEachIndexed { index, scale ->
        drawCircle(
            color = tint.copy(alpha = 0.30f + index * 0.16f),
            radius = maxRadius * scale,
            center = center,
            style = Stroke(width = ringStroke, pathEffect = dashEffect),
        )
    }
    // Faint sweep sector + leading edge.
    val sweep = 42f
    drawArc(
        color = tint.copy(alpha = 0.13f),
        startAngle = -90f,
        sweepAngle = sweep,
        useCenter = true,
        topLeft = Offset(center.x - maxRadius, center.y - maxRadius),
        size = Size(maxRadius * 2f, maxRadius * 2f),
    )
    val edgeRad = (-90.0 + sweep) * PI / 180.0
    drawLine(
        color = tint.copy(alpha = 0.75f),
        start = center,
        end =
        Offset(
            center.x + (cos(edgeRad) * maxRadius).toFloat(),
            center.y + (sin(edgeRad) * maxRadius).toFloat(),
        ),
        strokeWidth = size.minDimension * 0.02f,
        cap = StrokeCap.Round,
    )
    // A couple of discovery "blips".
    listOf(0.68f to 32.0, 0.38f to 205.0).forEach { (scale, deg) ->
        val r = maxRadius * scale
        val a = deg * PI / 180.0
        drawCircle(
            color = tint,
            radius = size.minDimension * 0.022f,
            center =
            Offset(
                center.x + (cos(a) * r).toFloat(),
                center.y + (sin(a) * r).toFloat(),
            ),
        )
    }
    drawCircle(color = tint, radius = size.minDimension * 0.03f, center = center)
}

private fun DrawScope.drawBrokenLink(tint: Color, accent: Color) {
    val w = size.width
    val h = size.height
    val linkW = w * 0.30f
    val linkH = h * 0.46f
    val stroke = size.minDimension * 0.05f
    val corner = CornerRadius(linkH / 2f, linkH / 2f)
    val linkSize = Size(linkW, linkH)
    val leftCenter = Offset(w * 0.345f, h * 0.515f)
    val rightCenter = Offset(w * 0.655f, h * 0.485f)
    rotate(degrees = -28f, pivot = leftCenter) {
        drawRoundRect(
            color = tint,
            topLeft = Offset(leftCenter.x - linkW / 2f, leftCenter.y - linkH / 2f),
            size = linkSize,
            cornerRadius = corner,
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
    }
    rotate(degrees = 28f, pivot = rightCenter) {
        drawRoundRect(
            color = tint,
            topLeft = Offset(rightCenter.x - linkW / 2f, rightCenter.y - linkH / 2f),
            size = linkSize,
            cornerRadius = corner,
            style = Stroke(width = stroke, cap = StrokeCap.Round),
        )
    }
    // Spark at the break.
    val mid = Offset(w * 0.5f, h * 0.5f)
    val arm = size.minDimension * 0.085f
    val accentStroke = size.minDimension * 0.035f
    for (dir in intArrayOf(-1, 1)) {
        drawLine(
            color = accent,
            start = Offset(mid.x - arm, mid.y + dir * arm),
            end = Offset(mid.x + arm, mid.y - dir * arm),
            strokeWidth = accentStroke,
            cap = StrokeCap.Round,
        )
    }
}

private fun DrawScope.drawScreenWithSlash(tint: Color, slashColor: Color) {
    val w = size.width
    val h = size.height
    val screenW = w * 0.62f
    val screenH = h * 0.50f
    val left = (w - screenW) / 2f
    val top = h * 0.22f
    val stroke = size.minDimension * 0.04f
    drawRoundRect(
        color = tint,
        topLeft = Offset(left, top),
        size = Size(screenW, screenH),
        cornerRadius = CornerRadius(screenH * 0.16f, screenH * 0.16f),
        style = Stroke(width = stroke, cap = StrokeCap.Round),
    )
    val standY = top + screenH + stroke
    drawLine(
        color = tint.copy(alpha = 0.7f),
        start = Offset(w * 0.42f, standY),
        end = Offset(w * 0.58f, standY),
        strokeWidth = stroke,
        cap = StrokeCap.Round,
    )
    drawLine(
        color = tint.copy(alpha = 0.7f),
        start = Offset(w * 0.5f, standY),
        end = Offset(w * 0.5f, standY + h * 0.10f),
        strokeWidth = stroke,
        cap = StrokeCap.Round,
    )
    val pad = screenW * 0.16f
    drawLine(
        color = slashColor,
        start = Offset(left + pad * 0.5f, top + screenH - pad * 0.5f),
        end = Offset(left + screenW - pad * 0.5f, top + pad * 0.5f),
        strokeWidth = stroke * 1.15f,
        cap = StrokeCap.Round,
    )
}
