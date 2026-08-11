package com.luminaflex.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

/**
 * LuminaFlex brand mark: two remote endpoints opening onto one light-filled portal.
 *
 * Opposing flexible frames suggest a shared workspace without borrowing the
 * stock monitor, play, or Cast silhouettes used by other remote-desktop apps.
 */
@Composable
fun LuminaBrandMark(color: Color, modifier: Modifier = Modifier, contentDescription: String? = null) {
    Canvas(
        modifier =
        if (contentDescription == null) {
            modifier
        } else {
            modifier.semantics { this.contentDescription = contentDescription }
        },
    ) {
        val unit = size.minDimension
        val strokeWidth = unit * 0.09f
        val topLeftFrame =
            Path().apply {
                moveTo(unit * 0.68f, unit * 0.24f)
                lineTo(unit * 0.4f, unit * 0.24f)
                quadraticBezierTo(unit * 0.24f, unit * 0.24f, unit * 0.24f, unit * 0.4f)
                lineTo(unit * 0.24f, unit * 0.68f)
            }
        val bottomRightFrame =
            Path().apply {
                moveTo(unit * 0.32f, unit * 0.76f)
                lineTo(unit * 0.6f, unit * 0.76f)
                quadraticBezierTo(unit * 0.76f, unit * 0.76f, unit * 0.76f, unit * 0.6f)
                lineTo(unit * 0.76f, unit * 0.32f)
            }
        val frameStyle =
            Stroke(
                width = strokeWidth,
                cap = StrokeCap.Round,
                join = StrokeJoin.Round,
            )
        drawPath(
            path = topLeftFrame,
            color = color,
            style = frameStyle,
        )
        drawPath(
            path = bottomRightFrame,
            color = color,
            style = frameStyle,
        )

        val center = Offset(unit * 0.5f, unit * 0.5f)
        val outer = unit * 0.12f
        val inner = unit * 0.038f
        val spark =
            Path().apply {
                moveTo(center.x, center.y - outer)
                lineTo(center.x + inner, center.y - inner)
                lineTo(center.x + outer, center.y)
                lineTo(center.x + inner, center.y + inner)
                lineTo(center.x, center.y + outer)
                lineTo(center.x - inner, center.y + inner)
                lineTo(center.x - outer, center.y)
                lineTo(center.x - inner, center.y - inner)
                close()
            }
        drawPath(path = spark, color = color)
    }
}
