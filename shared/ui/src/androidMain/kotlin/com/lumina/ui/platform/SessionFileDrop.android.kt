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
import kotlinx.coroutines.launch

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
                        val paths =
                            buildList {
                                for (index in 0 until clip.itemCount) {
                                    val uri = clip.getItemAt(index).uri ?: continue
                                    stageAndroidContentUri(context, uri).onSuccess { add(it) }
                                }
                            }
                        if (paths.isNotEmpty()) {
                            onFilesDropped(paths)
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
    val stagingDir = transferStagingDirectory()
    val resolver = context.contentResolver
    val displayName =
        resolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            if (nameIndex >= 0 && cursor.moveToFirst()) cursor.getString(nameIndex) else null
        } ?: uri.lastPathSegment ?: "upload.bin"

    val target = stagingDir / stagedTransferFileName("drop", newFileTransferTaskId(), displayName)

    return runCatching {
        LuminaOkio.ensureDirectory(stagingDir).getOrThrow()
        val stagedFile = java.io.File(target.toString())
        try {
            resolver.openInputStream(uri)?.use { input ->
                stagedFile.outputStream().use { output ->
                    input.copyTo(output, STREAM_COPY_BUFFER_BYTES)
                }
            } ?: error("Couldn't read dropped file")
        } catch (failure: Exception) {
            stagedFile.delete()
            throw failure
        }
        target.toString()
    }
}
