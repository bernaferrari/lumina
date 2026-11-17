package com.lumina.ui.preview

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import org.koin.core.annotation.Singleton

private val previewFile = Regex("[a-zA-Z0-9._-]+\\.jpg")

@Singleton
class HostPreviewStore {
    internal suspend fun removeLegacyPreviews() = withContext(Dispatchers.IO) {
        val directory = legacyPreviewDirectory() ?: return@withContext
        removeLegacyPreviewFiles(FileSystem.SYSTEM, directory)
    }
}

internal fun removeLegacyPreviewFiles(files: FileSystem, directory: Path) {
    val root = runCatching { files.metadataOrNull(directory) }.getOrNull() ?: return
    if (!root.isDirectory || root.symlinkTarget != null) return
    for (entry in runCatching { files.list(directory) }.getOrDefault(emptyList())) {
        if (!previewFile.matches(entry.name)) continue
        val metadata = runCatching { files.metadataOrNull(entry) }.getOrNull() ?: continue
        if (metadata.isRegularFile && metadata.symlinkTarget == null) {
            runCatching { files.delete(entry) }
        }
    }
}

internal expect fun legacyPreviewDirectory(): Path?
