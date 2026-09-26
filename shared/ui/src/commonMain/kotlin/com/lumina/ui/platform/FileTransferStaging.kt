package com.lumina.ui.platform

import com.lumina.engine.platform.resolveUploadStagingDirectory
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.copyTo
import io.github.vinceglb.filekit.name
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import kotlin.jvm.JvmInline
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

/** Local identity for one staged file-transfer task. It never crosses the protocol boundary. */
@JvmInline
internal value class FileTransferTaskId(val value: String)

internal fun newFileTransferTaskId(): FileTransferTaskId = FileTransferTaskId(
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
    val stagingDir = transferStagingDirectory()
    val target = stagingDir / stagedTransferFileName("upload", newFileTransferTaskId(), file.name)
    LuminaOkio.ensureDirectory(stagingDir).getOrThrow()
    file.copyTo(PlatformFile(target.toString()))
    target.toString()
}

suspend fun stageClipboardImageForTransfer(image: ClipboardContent.Image): Result<String> {
    val stagingDir = transferStagingDirectory()
    val target = stagingDir / stagedTransferFileName("clipboard", newFileTransferTaskId(), image.fileName)

    return runCatching {
        LuminaOkio.ensureDirectory(stagingDir).getOrThrow()
        LuminaOkio.writeBytes(target, image.bytes).getOrThrow()
        target.toString()
    }
}

/** Runs [purgeStaleStagingFiles] once per process, on first staging use. */
private val purgeStaleStagingOnFirstUse: Unit by lazy { purgeStaleStagingFiles() }

/**
 * Resolves the transfer staging root. The first call of a process also cleans
 * up files left behind by previous runs.
 */
internal fun transferStagingDirectory(): Path {
    purgeStaleStagingOnFirstUse
    return resolveUploadStagingDirectory().toPath()
}

/** Deletes staged transfer files older than [maxAgeMs]; best effort, never throws. */
internal fun purgeStaleStagingFiles(maxAgeMs: Long = 24.hours.inWholeMilliseconds) {
    purgeStaleFilesIn(resolveUploadStagingDirectory().toPath(), maxAgeMs)
}

/** Directory-scoped core of [purgeStaleStagingFiles], kept separately so it is testable. */
internal fun purgeStaleFilesIn(directory: Path, maxAgeMs: Long) {
    val fileSystem = FileSystem.SYSTEM
    if (!fileSystem.exists(directory)) return
    val cutoff = Clock.System.now().toEpochMilliseconds() - maxAgeMs
    fileSystem.list(directory).forEach { name ->
        val staged = directory / name
        val lastModified = fileSystem.metadataOrNull(staged)?.lastModifiedAtMillis ?: return@forEach
        if (lastModified <= cutoff) runCatching { fileSystem.delete(staged) }
    }
}

/** Removes a staged file once its transfer is finished; true when the path is gone. */
internal fun deleteStagedTransfer(path: String): Boolean {
    val staged = path.toPath()
    val fileSystem = FileSystem.SYSTEM
    if (!fileSystem.exists(staged)) return true
    return runCatching { fileSystem.delete(staged) }.isSuccess
}
