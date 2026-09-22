package com.luminaflex.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp

/** Window bounds for modal content, without emitting any node in the caller's layout. */
@Composable
internal fun DialogHostConstraints(content: @Composable (maxWidth: Dp, maxHeight: Dp) -> Unit) {
    val size = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    content(with(density) { size.width.toDp() }, with(density) { size.height.toDp() })
}
