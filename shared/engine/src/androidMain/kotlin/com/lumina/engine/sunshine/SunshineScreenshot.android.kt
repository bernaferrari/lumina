package com.lumina.engine.sunshine

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.Surface
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

private var SunshineStreamController.captureSurface: Surface?
    get() = surfaceRegistry[this]
    set(value) {
        if (value == null) surfaceRegistry.remove(this) else surfaceRegistry[this] = value
    }

private val surfaceRegistry = java.util.Collections.synchronizedMap(java.util.WeakHashMap<SunshineStreamController, Surface>())

actual suspend fun SunshineStreamController.captureScreenshot(): SunshineScreenshot? {
    val surface = captureSurface ?: return null
    if (!surface.isValid) return null
    val state = state.value
    val width = state.width.takeIf { it in 1..7680 } ?: 1280
    val height = state.height.takeIf { it in 1..4320 } ?: 720
    if (width.toLong() * height > 33_177_600L) return null
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    // PixelCopy cannot be cancelled. Keep ownership until its callback even if
    // the caller leaves the session, then release the bitmap in every path.
    val pixels = try {
        val result = withContext(NonCancellable) {
            suspendCoroutine<Int> { continuation ->
                try {
                    PixelCopy.request(surface, bitmap, { code -> continuation.resume(code) }, Handler(Looper.getMainLooper()))
                } catch (_: IllegalArgumentException) {
                    continuation.resume(PixelCopy.ERROR_UNKNOWN)
                }
            }
        }
        currentCoroutineContext().ensureActive()
        if (result != PixelCopy.SUCCESS) return null
        IntArray(width * height).also { bitmap.getPixels(it, 0, width, 0, 0, width, height) }
    } finally {
        bitmap.recycle()
    }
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

internal fun SunshineStreamController.registerSunshineSurface(surface: Surface) {
    captureSurface = surface
}
internal fun SunshineStreamController.unregisterSunshineSurface(surface: Surface) {
    if (captureSurface === surface) captureSurface = null
}
