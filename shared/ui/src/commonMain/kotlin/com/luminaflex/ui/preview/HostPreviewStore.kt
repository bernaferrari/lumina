package com.luminaflex.ui.preview

import androidx.compose.ui.graphics.ImageBitmap
import com.luminaflex.engine.protocol.VideoFrame
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.koin.core.annotation.Singleton

@Singleton
class HostPreviewStore {
    private val _previewPaths = MutableStateFlow<Map<String, String>>(emptyMap())
    val previewPaths: StateFlow<Map<String, String>> = _previewPaths.asStateFlow()

    suspend fun saveFromFrame(hostId: String, frame: VideoFrame) {
        if (hostId.isBlank() || frame.width <= 0 || frame.height <= 0) return
        val thumbnail = downscaleFrame(frame, maxWidth = 480)
        val path = encodePreviewToFile(hostId, thumbnail) ?: return
        _previewPaths.value = _previewPaths.value + (hostId to path)
    }

    suspend fun loadBitmap(hostId: String): ImageBitmap? {
        val path = _previewPaths.value[hostId] ?: readStoredPath(hostId) ?: return null
        return decodePreviewFromFile(path)?.also {
            if (_previewPaths.value[hostId] == null) {
                _previewPaths.value = _previewPaths.value + (hostId to path)
            }
        }
    }

    suspend fun warmCache(hostIds: List<String>) {
        hostIds.forEach { id ->
            if (_previewPaths.value[id] == null) {
                readStoredPath(id)?.let { path ->
                    _previewPaths.value = _previewPaths.value + (id to path)
                }
            }
        }
    }
}

internal fun downscaleFrame(frame: VideoFrame, maxWidth: Int): VideoFrame {
    if (frame.width <= maxWidth) return frame
    val scale = maxWidth.toFloat() / frame.width
    val newW = maxWidth
    val newH = (frame.height * scale).toInt().coerceAtLeast(1)
    val srcStride = frame.stride.coerceAtLeast(frame.width * 4)
    val dst = ByteArray(newW * newH * 4)
    for (y in 0 until newH) {
        val srcY = (y / scale).toInt().coerceIn(0, frame.height - 1)
        for (x in 0 until newW) {
            val srcX = (x / scale).toInt().coerceIn(0, frame.width - 1)
            val srcIndex = srcY * srcStride + srcX * 4
            val dstIndex = (y * newW + x) * 4
            if (srcIndex + 3 < frame.data.size) {
                dst[dstIndex] = frame.data[srcIndex]
                dst[dstIndex + 1] = frame.data[srcIndex + 1]
                dst[dstIndex + 2] = frame.data[srcIndex + 2]
                dst[dstIndex + 3] = frame.data[srcIndex + 3]
            }
        }
    }
    return frame.copy(width = newW, height = newH, data = dst, stride = newW * 4)
}

internal expect suspend fun encodePreviewToFile(hostId: String, frame: VideoFrame): String?

internal expect suspend fun decodePreviewFromFile(path: String): ImageBitmap?

internal expect suspend fun readStoredPath(hostId: String): String?
