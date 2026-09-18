package com.luminaflex.ui.components.session

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** Original vectors, sharing the angular vocabulary of Omarchy's shell. */
internal object CompanionToolbarIcons {
    // Broken outer frame and inset doorway echo the host's launcher mark.
    val Menu: ImageVector = ImageVector.Builder("OmarchyMenu", 24.dp, 24.dp, 24f, 24f).apply {
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Square,
            strokeLineJoin = StrokeJoin.Miter,
        ) {
            moveTo(3f, 11f)
            verticalLineTo(3f)
            horizontalLineTo(21f)
            verticalLineTo(21f)
            horizontalLineTo(14f)
            moveTo(10f, 21f)
            horizontalLineTo(3f)
            verticalLineTo(15f)
            moveTo(12f, 3f)
            verticalLineTo(7f)
            horizontalLineTo(7f)
            verticalLineTo(17f)
            horizontalLineTo(17f)
            verticalLineTo(7f)
            horizontalLineTo(16f)
        }
    }.build()

    // Two small keys and one wide key: a miniature programmable control deck.
    val Deck: ImageVector = ImageVector.Builder("ControlDeck", 24.dp, 24.dp, 24f, 24f).apply {
        path(
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.8f,
            strokeLineCap = StrokeCap.Square,
            strokeLineJoin = StrokeJoin.Miter,
        ) {
            moveTo(3f, 3f)
            horizontalLineTo(10f)
            verticalLineTo(10f)
            horizontalLineTo(3f)
            close()
            moveTo(14f, 3f)
            horizontalLineTo(21f)
            verticalLineTo(10f)
            horizontalLineTo(14f)
            close()
            moveTo(3f, 14f)
            horizontalLineTo(21f)
            verticalLineTo(21f)
            horizontalLineTo(3f)
            close()
        }
    }.build()
}
