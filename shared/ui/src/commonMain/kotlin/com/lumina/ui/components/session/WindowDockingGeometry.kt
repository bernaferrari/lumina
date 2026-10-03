package com.lumina.ui.components.session

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal data class WindowDockingGeometry(val reservedWidth: Dp, val left: Dp, val top: Dp, val width: Dp, val height: Dp)

/** One fraction keeps the interactive panel and the measured video viewport in sync. */
internal fun windowDockingGeometry(
    fraction: Float,
    pinnedWidth: Dp,
    videoTop: Dp,
    videoHeight: Dp,
    immersive: Boolean,
): WindowDockingGeometry {
    val progress = fraction.coerceIn(0f, 1f)
    fun between(from: Dp, to: Dp) = from + (to - from) * progress
    return WindowDockingGeometry(
        reservedWidth = pinnedWidth * progress,
        left = between(12.dp, 0.dp),
        top = between(if (immersive) 12.dp else 64.dp, videoTop),
        width = between(300.dp, pinnedWidth),
        height = between((videoTop + videoHeight - 88.dp).coerceAtLeast(120.dp), videoHeight),
    )
}
