package com.lumina.ui.render

import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
    onFramePresented: (Long?) -> Unit,
) {
    val attached = remember(nativeSessionGeneration) { arrayOfNulls<Any>(1) }
    val dimensions = rememberUpdatedState(width to height)
    DisposableEffect(nativeSessionGeneration) {
        onDispose { attached[0]?.let { VideoDecoderSurface.detach(nativeSessionGeneration, it) } }
    }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            SurfaceView(context).apply {
                setZOrderOnTop(false)
                holder.addCallback(
                    object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            attached[0] = holder.surface
                            VideoDecoderSurface.attach(
                                nativeSessionGeneration,
                                holder.surface,
                                dimensions.value.first,
                                dimensions.value.second,
                            )
                        }

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, viewWidth: Int, viewHeight: Int) {
                            attached[0] = holder.surface
                            VideoDecoderSurface.attach(
                                nativeSessionGeneration,
                                holder.surface,
                                dimensions.value.first,
                                dimensions.value.second,
                            )
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            attached[0]?.let { VideoDecoderSurface.detach(nativeSessionGeneration, it) }
                            attached[0] = null
                        }
                    },
                )
            }
        },
        update = { view ->
            // The zoom is the parent's graphics layer, which the cursor and every overlay share,
            // and a SurfaceView follows its ancestors' transforms. Scaling the view as well zoomed
            // the picture twice (zoom²) while the pointer drawn over it zoomed once, so the two
            // drifted apart and the picture outran the fingers. [viewportZoom] and the pans stay
            // in the signature for platforms whose native views ignore Compose layers (iOS).
            // Resize the surface only when the decoder-visible video size
            // actually changed (mirrors SunshineVideoSurface): a resize
            // recreates the surface, and every recreation forces the decoder
            // to release/reconfigure its codec.
            if (view.holder.surfaceFrame.width() != width || view.holder.surfaceFrame.height() != height) {
                view.holder.setFixedSize(width, height)
            }
            if (view.holder.surface.isValid) {
                attached[0] = view.holder.surface
                VideoDecoderSurface.attach(
                    nativeSessionGeneration,
                    view.holder.surface,
                    width.coerceAtLeast(1),
                    height.coerceAtLeast(1),
                )
            }
        },
    )
}
