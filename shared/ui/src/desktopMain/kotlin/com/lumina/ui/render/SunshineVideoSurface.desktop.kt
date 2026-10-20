package com.lumina.ui.render

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import com.lumina.engine.decode.DesktopNativePresent
import com.lumina.engine.sunshine.SunshineScreenshot
import com.lumina.engine.sunshine.SunshineStreamController
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.engine.sunshine.captureScreenshot
import com.lumina.ui.res.Res
import com.lumina.ui.res.app_sunshine_remote_desktop
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import java.awt.Canvas
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.HierarchyEvent
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.jetbrains.skia.Image as SkiaImage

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
    val state by controller.state.collectAsState()
    val surroundColor = MaterialTheme.colorScheme.surfaceContainerLow
    val frame = state.lastFrame
    val bitmap = remember(frame) { frame?.toImageBitmap() }
    val transformed = modifier.graphicsLayer {
        scaleX = viewportZoom.coerceAtLeast(0.01f)
        scaleY = viewportZoom.coerceAtLeast(0.01f)
        translationX = viewportPanX
        translationY = viewportPanY
    }

    if (DesktopNativePresent.available && state.phase == SunshineStreamPhase.STREAMING && !state.nativePresentationFallback) {
        NativeSunshineSurface(controller, transformed, bitmap, state.decodedFrames > 0, surroundColor)
    } else if (bitmap == null) {
        androidx.compose.foundation.layout.Box(transformed.background(surroundColor))
    } else {
        Image(
            bitmap = bitmap,
            contentDescription = stringResource(Res.string.app_sunshine_remote_desktop),
            contentScale = ContentScale.FillBounds,
            modifier = transformed,
        )
    }
}

@Composable
private fun NativeSunshineSurface(
    controller: SunshineStreamController,
    modifier: Modifier,
    fallbackBitmap: androidx.compose.ui.graphics.ImageBitmap?,
    hasDecodedFrame: Boolean,
    surroundColor: Color,
) {
    val l10nSunshineRemoteDesktop = stringResource(Res.string.app_sunshine_remote_desktop)
    var viewHandle by remember(controller) { mutableStateOf(0L) }
    var useRasterFallback by remember(controller) { mutableStateOf(false) }
    var lastNativeScreenshot by remember(controller) { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    val disposed = remember(controller) { AtomicBoolean(false) }
    LaunchedEffect(controller) {
        val created = AtomicLong(0L)
        try {
            val handle = withContext(Dispatchers.IO) {
                DesktopNativePresent.createView().also(created::set)
            }
            if (!disposed.get()) {
                viewHandle = handle
                useRasterFallback = handle == 0L
                created.set(0L)
            }
        } finally {
            created.getAndSet(0L).takeIf { it != 0L }?.let(DesktopNativePresent::destroyView)
        }
    }
    DisposableEffect(controller) {
        onDispose {
            disposed.set(true)
            val handle = viewHandle
            controller.detachPresentationView(handle)
            DesktopNativePresent.detachFromParent(handle)
            DesktopNativePresent.destroyView(handle)
            viewHandle = 0L
        }
    }

    LaunchedEffect(viewHandle, hasDecodedFrame) {
        val handle = viewHandle
        if (handle == 0L || !hasDecodedFrame || useRasterFallback) return@LaunchedEffect
        // An accepted enqueue is not proof that AppKit presented it. If the
        // first decoded frame never reaches the layer, show the cached frame
        // and let subsequent packets use the existing RGBA decoder route.
        delay(2_000)
        if (!withContext(Dispatchers.IO) { DesktopNativePresent.isReadyForDisplay(handle) }) {
            lastNativeScreenshot = controller.captureScreenshot()?.toImageBitmap() ?: fallbackBitmap
            withContext(Dispatchers.IO) { controller.detachPresentationView(handle) }
            DesktopNativePresent.detachFromParent(handle)
            useRasterFallback = true
        }
    }

    if (useRasterFallback) {
        val image = fallbackBitmap ?: lastNativeScreenshot
        if (image == null) {
            androidx.compose.foundation.layout.Box(modifier.background(surroundColor))
        } else {
            Image(image, l10nSunshineRemoteDesktop, modifier, contentScale = ContentScale.FillBounds)
        }
        return
    }

    if (viewHandle == 0L) {
        if (fallbackBitmap == null) {
            androidx.compose.foundation.layout.Box(modifier.background(surroundColor))
        } else {
            Image(fallbackBitmap, l10nSunshineRemoteDesktop, modifier, contentScale = ContentScale.FillBounds)
        }
        return
    }

    fun bindCanvas(canvas: Canvas) {
        val handle = viewHandle
        if (handle == 0L) return
        val attached = CanvasNativePresentation.attach(handle, canvas)
        if (attached) {
            controller.attachPresentationView(handle)
        } else {
            controller.detachPresentationView(handle)
            DesktopNativePresent.detachFromParent(handle)
        }
    }

    SwingPanel(
        modifier = modifier.background(surroundColor),
        factory = {
            Canvas().apply {
                background = java.awt.Color(surroundColor.red, surroundColor.green, surroundColor.blue)
                isFocusable = false
                addHierarchyListener { event ->
                    if (event.changeFlags and HierarchyEvent.DISPLAYABILITY_CHANGED.toLong() != 0L) {
                        bindCanvas(this)
                    }
                }
                addComponentListener(object : ComponentAdapter() {
                    override fun componentResized(event: ComponentEvent) {
                        bindCanvas(this@apply)
                    }
                })
            }
        },
        update = { canvas ->
            canvas.background = java.awt.Color(surroundColor.red, surroundColor.green, surroundColor.blue)
            bindCanvas(canvas)
        },
    )
}

private fun SunshineScreenshot.toImageBitmap() = if (width <= 0 || height <= 0 || stride < width * 4 || rgba.size < stride * height) {
    null
} else {
    SkiaImage.makeRaster(
        ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL),
        rgba,
        stride,
    ).toComposeImageBitmap()
}
