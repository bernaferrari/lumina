package com.luminaflex.ui.render

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.Modifier
import com.luminaflex.engine.sunshine.SunshineScreenshot
import com.luminaflex.engine.sunshine.SunshineStreamController
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image as SkiaImage
import org.jetbrains.skia.ImageInfo

@Composable
actual fun SunshineVideoSurface(controller: SunshineStreamController, modifier: Modifier, viewportZoom: Float, viewportPanX: Float, viewportPanY: Float, videoWidth: Int, videoHeight: Int) {
    val state by controller.state.collectAsState()
    val frame = state.lastFrame
    val bitmap = remember(frame) { frame?.toImageBitmap() }

    if (bitmap == null) {
        androidx.compose.foundation.layout.Box(modifier.background(Color.Black))
    } else {
        Image(
            bitmap = bitmap,
            contentDescription = "Sunshine remote desktop",
            contentScale = ContentScale.FillBounds,
            modifier = modifier
                .graphicsLayer {
                    scaleX = viewportZoom.coerceAtLeast(0.01f)
                    scaleY = viewportZoom.coerceAtLeast(0.01f)
                    translationX = viewportPanX
                    translationY = viewportPanY
                },
        )
    }
}

private fun SunshineScreenshot.toImageBitmap() =
    if (width <= 0 || height <= 0 || stride < width * 4 || rgba.size < stride * height) {
        null
    } else {
        SkiaImage.makeRaster(
            ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL),
            rgba,
            stride,
        ).toComposeImageBitmap()
    }
