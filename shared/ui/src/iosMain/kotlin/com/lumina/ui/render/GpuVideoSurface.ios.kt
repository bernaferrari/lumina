package com.lumina.ui.render

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.UIKitView
import com.lumina.engine.decode.VideoDecoderSurface
import kotlinx.cinterop.ExperimentalForeignApi
import lumina_ffi.LuminaGpuVideoView
import platform.CoreGraphics.CGAffineTransformConcat
import platform.CoreGraphics.CGAffineTransformMakeScale
import platform.CoreGraphics.CGAffineTransformMakeTranslation

@OptIn(ExperimentalForeignApi::class)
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

    UIKitView(
        modifier = modifier,
        factory = {
            LuminaGpuVideoView().also { view ->
                view.opaque = false
                view.backgroundColor = platform.UIKit.UIColor.clearColor
                VideoDecoderSurface.attach(view, width.coerceAtLeast(1), height.coerceAtLeast(1))
            }
        },
        update = { view ->
            val scale = CGAffineTransformMakeScale(viewportZoom.toDouble(), viewportZoom.toDouble())
            val translation = CGAffineTransformMakeTranslation(viewportPanX.toDouble(), viewportPanY.toDouble())
            view.transform = CGAffineTransformConcat(scale, translation)
            VideoDecoderSurface.attach(view, width.coerceAtLeast(1), height.coerceAtLeast(1))
        },
    )
}
