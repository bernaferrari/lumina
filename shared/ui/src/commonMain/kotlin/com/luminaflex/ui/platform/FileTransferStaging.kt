package com.luminaflex.ui.platform

import com.luminaflex.engine.platform.resolveUploadStagingDirectory
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.absolutePath
import io.github.vinceglb.filekit.name
import io.github.vinceglb.filekit.readBytes
import okio.Path.Companion.toPath

internal suspend fun stagePlatformFileForTransfer(file: PlatformFile): Result<String> {
    return Result.success(file.absolutePath())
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