package com.luminaflex.ui.render

import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.luminaflex.engine.sunshine.SunshineStreamController

@Composable
actual fun SunshineVideoSurface(
    controller: SunshineStreamController,
    modifier: Modifier,
    viewportZoom: Float,
    viewportPanX: Float,
    viewportPanY: Float,
    videoWidth: Int,
    videoHeight: Int,
) {
    var attached by remember(controller) { mutableStateOf<Surface?>(null) }
    DisposableEffect(controller) {
        onDispose { attached?.let(controller::detachSurface) }
    }
    key(controller) {
        AndroidView(
            modifier = modifier,
            factory = { context ->
                SurfaceView(context).apply {
                    setZOrderOnTop(false)
                    // Keep decoder buffers stable while the phone viewport expands.
                    holder.setFixedSize(videoWidth, videoHeight)
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            attached = holder.surface
                            controller.attachSurface(holder.surface)
                        }
                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                            attached = holder.surface
                            controller.attachSurface(holder.surface)
                        }
                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            controller.detachSurface(holder.surface)
                            attached = null
                        }
                    })
                }
            },
            update = { view ->
                if (view.holder.surfaceFrame.width() != videoWidth || view.holder.surfaceFrame.height() != videoHeight) {
                    view.holder.setFixedSize(videoWidth, videoHeight)
                }
                view.scaleX = viewportZoom
                view.scaleY = viewportZoom
                view.translationX = viewportPanX
                view.translationY = viewportPanY
            },
        )
    }
}
