package com.lumina.ui.render

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
    onFramePresented: (Long?) -> Unit,
) {
    val attached = remember(nativeSessionGeneration) { arrayOfNulls<LuminaGpuVideoView>(1) }
    val presented = rememberUpdatedState(onFramePresented)
    DisposableEffect(nativeSessionGeneration) {
        onDispose {
            attached[0]?.let {
                it.framePresented = null
                VideoDecoderSurface.detach(nativeSessionGeneration, it)
            }
            presented.value(null)
        }
    }

    UIKitView(
        modifier = modifier,
        factory = {
            LuminaGpuVideoView().also { view ->
                view.opaque = false
                view.backgroundColor = platform.UIKit.UIColor.clearColor
                view.framePresented = { timestamp -> presented.value(timestamp?.longLongValue) }
                attached[0] = view
                VideoDecoderSurface.attach(nativeSessionGeneration, view, width.coerceAtLeast(1), height.coerceAtLeast(1))
            }
        },
        update = { view ->
            val scale = CGAffineTransformMakeScale(viewportZoom.toDouble(), viewportZoom.toDouble())
            val translation = CGAffineTransformMakeTranslation(viewportPanX.toDouble(), viewportPanY.toDouble())
            view.transform = CGAffineTransformConcat(scale, translation)
            VideoDecoderSurface.attach(nativeSessionGeneration, view, width.coerceAtLeast(1), height.coerceAtLeast(1))
        },
    )
}
