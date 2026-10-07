package com.lumina.ui.platform

import android.net.Uri
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.mimeTypes
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Streams dropped content in fixed chunks so large drops never load fully into memory. */
private const val STREAM_COPY_BUFFER_BYTES = 8 * 1024

@Composable
actual fun rememberSessionFileDropModifier(enabled: Boolean, onFilesDropped: (List<String>) -> Unit): Modifier {
    if (!enabled) return Modifier

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val target =
        remember(context, onFilesDropped) {
            object : DragAndDropTarget {
                override fun onDrop(event: DragAndDropEvent): Boolean {
                    val clip = event.toAndroidDragEvent().clipData ?: return false
                    scope.launch {
                        val paths = mutableListOf<String>()
                        var handedOff = false
                        try {
                            for (index in 0 until clip.itemCount) {
                                val uri = clip.getItemAt(index).uri ?: continue
                                stageAndroidContentUri(context, uri).onSuccess { paths.add(it) }
                            }
                            if (paths.isNotEmpty()) onFilesDropped(paths.toList())
                            handedOff = true
                        } finally {
                            // Claimed uploads survive; cancelled/unconsumed drops do not leak copies.
                            if (!handedOff) withContext(NonCancellable) {
                                paths.forEach { discardUnclaimedStagedTransfer(it) }
                            }
                        }
                    }
                    return true
                }
            }
        }

    return Modifier.dragAndDropTarget(
        shouldStartDragAndDrop = { event ->
            event.mimeTypes().any { mime ->
                mime == "text/uri-list" ||
                    mime.startsWith("image/") ||
                    mime.startsWith("video/") ||
                    mime.startsWith("application/")
            }
        },
        target = target,
    )
}

internal suspend fun stageAndroidContentUri(context: android.content.Context, uri: Uri): Result<String> {
    return try {
        val resolver = context.contentResolver
        val displayName = withContext(Dispatchers.IO) {
                resolver.query(uri, null, null, null, null)?.use { cursor ->
                    val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && cursor.moveToFirst()) cursor.getString(nameIndex) else null
                } ?: uri.lastPathSegment ?: "upload.bin"
        }
        stageTransfer("drop", displayName) { target ->
                resolver.openInputStream(uri)?.use { input ->
                    java.io.File(target.toString()).outputStream().use { output ->
                        val buffer = ByteArray(STREAM_COPY_BUFFER_BYTES)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                } ?: error("Couldn't read dropped file")
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }
}
