package com.luminaflex.ui.components

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import com.luminaflex.domain.model.HotCornerAction

private enum class ScreenCorner {
    TOP_START,
    TOP_END,
    BOTTOM_START,
    BOTTOM_END,
}

private fun ScreenCorner.toAction(): HotCornerAction = when (this) {
    ScreenCorner.TOP_START -> HotCornerAction.TOGGLE_TOOLBAR
    ScreenCorner.TOP_END -> HotCornerAction.TOGGLE_CURTAIN
    ScreenCorner.BOTTOM_START -> HotCornerAction.TOGGLE_WATCH_ONLY
    ScreenCorner.BOTTOM_END -> HotCornerAction.DISCONNECT
}

@Composable
fun HotCornerOverlay(
    enabled: Boolean,
    onAction: (HotCornerAction) -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    var size by remember { mutableStateOf(IntSize.Zero) }

    Box(
        modifier =
        modifier
            .fillMaxSize()
            .onSizeChanged { size = it }
            .then(
                if (enabled && size.width > 0 && size.height > 0) {
                    Modifier.pointerInput(size) {
                        val cornerSize = minOf(size.width, size.height) * 0.14f
                        detectTapGestures { offset ->
                            val corner =
                                when {
                                    offset.x <= cornerSize && offset.y <= cornerSize -> ScreenCorner.TOP_START
                                    offset.x >= size.width - cornerSize && offset.y <= cornerSize -> ScreenCorner.TOP_END
                                    offset.x <= cornerSize && offset.y >= size.height - cornerSize -> ScreenCorner.BOTTOM_START
                                    offset.x >= size.width - cornerSize && offset.y >= size.height - cornerSize -> ScreenCorner.BOTTOM_END
                                    else -> null
                                }
                            corner?.let { onAction(it.toAction()) }
                        }
                    }
                } else {
                    Modifier
                },
            ),
    ) {
        content()
    }
}
