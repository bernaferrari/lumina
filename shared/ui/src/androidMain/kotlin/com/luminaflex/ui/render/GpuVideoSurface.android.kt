package com.luminaflex.ui.render

import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import com.luminaflex.engine.decode.VideoDecoderSurface

@Composable
actual fun GpuVideoSurface(
    width: Int,
    height: Int,
    modifier: Modifier,
) {
    DisposableEffect(Unit) {
        onDispose { VideoDecoderSurface.detach() }
    }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            TextureView(context).apply {
                isOpaque = true
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(
                        surfaceTexture: SurfaceTexture,
                        viewWidth: Int,
                        viewHeight: Int,
                    ) {
                        VideoDecoderSurface.attach(
                            surfaceTexture,
                            width.coerceAtLeast(1),
                            height.coerceAtLeast(1),
                        )
                    }

                    override fun onSurfaceTextureSizeChanged(
                        surfaceTexture: SurfaceTexture,
                        viewWidth: Int,
                        viewHeight: Int,
                    ) {
                        VideoDecoderSurface.attach(
                            surfaceTexture,
                            width.coerceAtLeast(1),
                            height.coerceAtLeast(1),
                        )
                    }

                    override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                        VideoDecoderSurface.detach()
                        return true
                    }

                    override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) = Unit
                }
            }
        },
        update = { view ->
            if (view.isAvailable) {
                view.surfaceTexture?.let { texture ->
                    VideoDecoderSurface.attach(
                        texture,
                        width.coerceAtLeast(1),
                        height.coerceAtLeast(1),
                    )
                }
            }
        },
    )
}