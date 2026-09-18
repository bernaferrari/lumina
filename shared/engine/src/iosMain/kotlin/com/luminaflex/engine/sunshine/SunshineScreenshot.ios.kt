package com.luminaflex.engine.sunshine

import com.luminaflex.engine.rust.FfiException
import com.luminaflex.engine.rust.IosFfiInterop
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import lumina_ffi.LuminaSunshineScreenshot
import platform.Foundation.NSData
import platform.posix.memcpy

private const val MAX_SCREENSHOT_WIDTH = 7680
private const val MAX_SCREENSHOT_HEIGHT = 4320
private const val MAX_SCREENSHOT_PIXELS = 33_177_600L
private const val MAX_SCREENSHOT_BYTES = 128L * 1024L * 1024L

@OptIn(ExperimentalForeignApi::class)
actual suspend fun SunshineStreamController.captureScreenshot(): SunshineScreenshot? = withContext(Dispatchers.IO) {
    val native = captureState.current() ?: return@withContext null
    val snapshot = try {
        IosFfiInterop.runResult("Capture Sunshine screenshot") { error ->
            native.captureScreenshotAndReturnError(error) as? LuminaSunshineScreenshot
                ?: throw FfiException("Capture Sunshine returned no result")
        }
    } catch (_: FfiException) {
        // Native capture is deliberately fail-closed. The shared UI turns this
        // typed capability failure into its generic unavailable message.
        throw SunshineUnsupportedCapabilityException(
            capability = SunshinePlaybackCapability.VIDEO,
            platform = "ios",
            operation = "capture Sunshine screenshot",
        )
    }

    val width = snapshot.width.toInt()
    val height = snapshot.height.toInt()
    val stride = snapshot.stride.toInt()
    val pixels = width.toLong() * height.toLong()
    val requiredBytes = stride.toLong() * height.toLong()
    if (
        width !in 1..MAX_SCREENSHOT_WIDTH ||
        height !in 1..MAX_SCREENSHOT_HEIGHT ||
        pixels !in 1..MAX_SCREENSHOT_PIXELS ||
        stride < width * 4 ||
        requiredBytes !in 1..MAX_SCREENSHOT_BYTES
    ) {
        unsupportedScreenshot()
    }

    if (snapshot.rgba.length.toLong() != requiredBytes) unsupportedScreenshot()
    val rgba = snapshot.rgba.toByteArray()
    if (rgba.size.toLong() != requiredBytes) unsupportedScreenshot()
    SunshineScreenshot(width, height, rgba, stride)
}

private fun unsupportedScreenshot(): Nothing = throw SunshineUnsupportedCapabilityException(
    capability = SunshinePlaybackCapability.VIDEO,
    platform = "ios",
    operation = "capture Sunshine screenshot",
)

@OptIn(ExperimentalForeignApi::class)
private fun NSData.toByteArray(): ByteArray {
    val length = this.length.toInt()
    if (length == 0) return ByteArray(0)
    return ByteArray(length).also { bytes ->
        bytes.usePinned { pinned ->
            memcpy(pinned.addressOf(0), this.bytes, length.toULong())
        }
    }
}
