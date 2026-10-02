package com.lumina.ui.render

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.lumina.engine.decode.VideoDecoderSurface

@Composable
actual fun GpuVideoSurface(
    width: Int,
    height: Int,
    modifier: Modifier,
    viewportZoom: Float,
    viewportPanX: Float,
    viewportPanY: Float,
    nativeSessionGeneration: Long,
) {
    DisposableEffect(Unit) {
        onDispose { VideoDecoderSurface.detach() }
    }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            SurfaceView(context).apply {
                setZOrderOnTop(false)
                holder.addCallback(
                    object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            VideoDecoderSurface.attach(
                                holder.surface,
                                width.coerceAtLeast(1),
                                height.coerceAtLeast(1),
                            )
                        }

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, viewWidth: Int, viewHeight: Int) {
                            VideoDecoderSurface.attach(
                                holder.surface,
                                width.coerceAtLeast(1),
                                height.coerceAtLeast(1),
                            )
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            VideoDecoderSurface.detach()
                        }
                    },
                )
            }
        },
        update = { view ->
            view.scaleX = viewportZoom
            view.scaleY = viewportZoom
            view.translationX = viewportPanX
            view.translationY = viewportPanY
            // Resize the surface only when the decoder-visible video size
            // actually changed (mirrors SunshineVideoSurface): a resize
            // recreates the surface, and every recreation forces the decoder
            // to release/reconfigure its codec.
            if (view.holder.surfaceFrame.width() != width || view.holder.surfaceFrame.height() != height) {
                view.holder.setFixedSize(width, height)
            }
            if (view.holder.surface.isValid) {
                VideoDecoderSurface.attach(
                    view.holder.surface,
                    width.coerceAtLeast(1),
                    height.coerceAtLeast(1),
                )
            }
        },
    )
}
