package com.luminaflex.ui.platform

import com.luminaflex.engine.platform.resolveUploadStagingDirectory
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.copyTo
import io.github.vinceglb.filekit.name
import kotlin.time.Clock
import okio.Path.Companion.toPath

/**
 * Materializes picker-backed files (including Android `content://` URIs) into
 * the app-owned directory consumed by the Rust transfer bridge. FileKit's
 * [copyTo] streams between platform handles, so large photos are not loaded
 * into the Kotlin heap.
 */
internal suspend fun stagePlatformFileForTransfer(file: PlatformFile): Result<String> = runCatching {
    val stagingDir = resolveUploadStagingDirectory().toPath()
    val safeName = LuminaOkio.sanitizeFileName(file.name)
    val uniquePrefix = Clock.System.now().toEpochMilliseconds().toString()
    val target = stagingDir / "lumina_upload_${uniquePrefix}_$safeName"
    LuminaOkio.ensureDirectory(stagingDir).getOrThrow()
    file.copyTo(PlatformFile(target.toString()))
    target.toString()
}

suspend fun stageClipboardImageForTransfer(image: ClipboardContent.Image): Result<String> {
    val stagingDir = resolveUploadStagingDirectory().toPath()
    val safeName = LuminaOkio.sanitizeFileName(image.fileName)
    val target = stagingDir / "lumina_clipboard_$safeName"

    return runCatching {
        LuminaOkio.ensureDirectory(stagingDir).getOrThrow()
        LuminaOkio.writeBytes(target, image.bytes).getOrThrow()
        target.toString()
    }
}
