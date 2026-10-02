package com.lumina.ui.render

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.graphics.toArgb
import com.lumina.engine.decode.DesktopNativePresent
import java.awt.Canvas
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.HierarchyEvent
import java.awt.Color as AwtColor

@Suppress("UNUSED_PARAMETER")
@Composable
actual fun GpuVideoSurface(width: Int, height: Int, modifier: Modifier, viewportZoom: Float, viewportPanX: Float, viewportPanY: Float) {
    val background = AwtColor(MaterialTheme.colorScheme.background.toArgb(), true)
    var viewHandle by remember { mutableStateOf(0L) }
    val bindingState = remember { booleanArrayOf(false, false) }

    DisposableEffect(Unit) {
        val handle = DesktopNativePresent.createView()
        if (handle == 0L) System.err.println("Native video surface could not be created")
        viewHandle = handle
        onDispose {
            DesktopNativePresent.clearActive()
            if (handle != 0L) {
                DesktopNativePresent.detachFromParent(handle)
                DesktopNativePresent.destroyView(handle)
            }
            viewHandle = 0L
        }
    }

    if (viewHandle == 0L) {
        return
    }

    fun bindCanvas(canvas: Canvas) {
        val handle = viewHandle
        if (handle == 0L) return
        val attached = canvas.isDisplayable && CanvasNativePresentation.attach(handle, canvas)
        if (canvas.isDisplayable && (!bindingState[0] || bindingState[1] != attached)) {
            System.err.println("Native video surface attached: $attached")
            bindingState[0] = true
            bindingState[1] = attached
        }
        if (attached) {
            // Rust owns desktop decode; no Kotlin decoder factory is called to
            // install VideoDecoderSurface handlers on this path.
            DesktopNativePresent.setActive(handle)
        } else {
            DesktopNativePresent.detachFromParent(handle)
            DesktopNativePresent.clearActive()
        }
    }

    SwingPanel(
        modifier = modifier,
        factory = {
            Canvas().apply {
                this.background = background
                isFocusable = false
                addHierarchyListener { event ->
                    if (event.changeFlags and HierarchyEvent.DISPLAYABILITY_CHANGED.toLong() != 0L) {
                        bindCanvas(this)
                    }
                }
                addComponentListener(
                    object : ComponentAdapter() {
                        override fun componentResized(e: ComponentEvent) {
                            bindCanvas(this@apply)
                        }
                    },
                )
            }
        },
        update = { canvas ->
            canvas.background = background
            bindCanvas(canvas)
        },
    )
}
