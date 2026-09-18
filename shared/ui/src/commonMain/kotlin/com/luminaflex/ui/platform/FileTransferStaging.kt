package com.luminaflex.ui.platform

import com.luminaflex.engine.platform.resolveUploadStagingDirectory
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.copyTo
import io.github.vinceglb.filekit.name
import kotlin.random.Random
import kotlin.time.Clock
import okio.Path.Companion.toPath

/** Local identity for one staged file-transfer task. It never crosses the protocol boundary. */
@JvmInline
internal value class FileTransferTaskId(val value: String)

internal fun newFileTransferTaskId(): FileTransferTaskId =
    FileTransferTaskId(
        "${Clock.System.now().toEpochMilliseconds().toString(36)}_${Random.nextLong().toString(16)}",
    )

internal fun stagedTransferFileName(kind: String, taskId: FileTransferTaskId, sourceName: String): String {
    val safeKind = LuminaOkio.sanitizeFileName(kind)
    val safeName = LuminaOkio.sanitizeFileName(sourceName)
    return "lumina_${safeKind}_${taskId.value}_$safeName"
}

/**
 * Materializes picker-backed files (including Android `content://` URIs) into
 * the app-owned directory consumed by the Rust transfer bridge. FileKit's
 * [copyTo] streams between platform handles, so large photos are not loaded
 * into the Kotlin heap.
 */
internal suspend fun stagePlatformFileForTransfer(file: PlatformFile): Result<String> = runCatching {
    val stagingDir = resolveUploadStagingDirectory().toPath()
    val target = stagingDir / stagedTransferFileName("upload", newFileTransferTaskId(), file.name)
    LuminaOkio.ensureDirectory(stagingDir).getOrThrow()
    file.copyTo(PlatformFile(target.toString()))
    target.toString()
}

suspend fun stageClipboardImageForTransfer(image: ClipboardContent.Image): Result<String> {
    val stagingDir = resolveUploadStagingDirectory().toPath()
    val target = stagingDir / stagedTransferFileName("clipboard", newFileTransferTaskId(), image.fileName)

    return runCatching {
        LuminaOkio.ensureDirectory(stagingDir).getOrThrow()
        LuminaOkio.writeBytes(target, image.bytes).getOrThrow()
        target.toString()
    }
}
