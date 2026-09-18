package com.luminaflex.engine.sunshine

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.Surface
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.CancellationException
import kotlin.coroutines.resume

private var SunshineStreamController.captureSurface: Surface?
    get() = surfaceRegistry[this]
    set(value) { if (value == null) surfaceRegistry.remove(this) else surfaceRegistry[this] = value }

private val surfaceRegistry = java.util.Collections.synchronizedMap(java.util.WeakHashMap<SunshineStreamController, Surface>())

actual suspend fun SunshineStreamController.captureScreenshot(): SunshineScreenshot? {
    val surface = captureSurface ?: return null
    if (!surface.isValid) return null
    val state = state.value
    val width = state.width.takeIf { it in 1..7680 } ?: 1280
    val height = state.height.takeIf { it in 1..4320 } ?: 720
    if (width.toLong() * height > 33_177_600L) return null
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val result = try {
        suspendCancellableCoroutine<Int> { continuation ->
            continuation.invokeOnCancellation { bitmap.recycle() }
            try {
                PixelCopy.request(surface, bitmap, { code ->
                    if (continuation.isActive) continuation.resume(code)
                }, Handler(Looper.getMainLooper()))
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                if (continuation.isActive) continuation.resume(PixelCopy.ERROR_UNKNOWN)
            }
        }
    } catch (error: CancellationException) {
        bitmap.recycle()
        throw error
    }
    if (result != PixelCopy.SUCCESS) {
        bitmap.recycle()
        return null
    }
    val pixels = IntArray(width * height)
    bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
    bitmap.recycle()
    val rgba = ByteArray(width * height * 4)
    pixels.forEachIndexed { index, pixel ->
        val offset = index * 4
        rgba[offset] = (pixel shr 16).toByte()
        rgba[offset + 1] = (pixel shr 8).toByte()
        rgba[offset + 2] = pixel.toByte()
        rgba[offset + 3] = (pixel ushr 24).toByte()
    }
    return SunshineScreenshot(width, height, rgba, width * 4)
}

internal fun SunshineStreamController.registerSunshineSurface(surface: Surface) { captureSurface = surface }
internal fun SunshineStreamController.unregisterSunshineSurface(surface: Surface) {
    if (captureSurface === surface) captureSurface = null
}
