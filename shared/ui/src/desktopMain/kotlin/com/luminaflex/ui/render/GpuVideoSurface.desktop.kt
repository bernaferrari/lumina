package com.luminaflex.ui.render

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import com.luminaflex.engine.decode.DesktopNativePresent
import com.luminaflex.engine.decode.VideoDecoderSurface
import java.awt.Canvas
import java.awt.Color
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.HierarchyEvent

@Suppress("UNUSED_PARAMETER")
@Composable
actual fun GpuVideoSurface(
    width: Int,
    height: Int,
    modifier: Modifier,
    viewportZoom: Float,
    viewportPanX: Float,
    viewportPanY: Float,
) {
    var viewHandle by remember { mutableStateOf(0L) }

    DisposableEffect(Unit) {
        val handle = DesktopNativePresent.createView()
        viewHandle = handle
        if (handle != 0L) {
            VideoDecoderSurface.attach(handle, width.coerceAtLeast(1), height.coerceAtLeast(1))
        }
        onDispose {
            VideoDecoderSurface.detach()
            DesktopNativePresent.destroyView(handle)
            viewHandle = 0L
        }
    }

    if (viewHandle == 0L) {
        return
    }

    SwingPanel(
        modifier = modifier,
        factory = {
            Canvas().apply {
                background = Color.BLACK
                isFocusable = false
                addHierarchyListener { event ->
                    if (event.changeFlags and HierarchyEvent.DISPLAYABILITY_CHANGED.toLong() != 0L &&
                        isDisplayable
                    ) {
                        DesktopNativePresent.attachToComponent(viewHandle, this)
                        VideoDecoderSurface.attach(
                            viewHandle,
                            width.coerceAtLeast(1),
                            height.coerceAtLeast(1),
                        )
                    }
                }
                addComponentListener(
                    object : ComponentAdapter() {
                        override fun componentResized(e: ComponentEvent) {
                            if (isDisplayable) {
                                DesktopNativePresent.attachToComponent(viewHandle, this@apply)
                            }
                        }
                    },
                )
            }
        },
        update = { canvas ->
            if (canvas.isDisplayable) {
                DesktopNativePresent.attachToComponent(viewHandle, canvas)
                VideoDecoderSurface.attach(
                    viewHandle,
                    width.coerceAtLeast(1),
                    height.coerceAtLeast(1),
                )
            }
        },
    )
}
