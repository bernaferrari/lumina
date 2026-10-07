package com.lumina.ui.platform

import com.lumina.engine.platform.resolveUploadStagingDirectory
import io.github.vinceglb.filekit.PlatformFile
import io.github.vinceglb.filekit.copyTo
import io.github.vinceglb.filekit.name
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import kotlin.jvm.JvmInline
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

@JvmInline
internal value class FileTransferTaskId(val value: String)

internal fun newFileTransferTaskId(): FileTransferTaskId = FileTransferTaskId(
    "${Clock.System.now().toEpochMilliseconds().toString(36)}_${Random.nextLong().toString(16)}",
)

internal fun stagedTransferDirectoryName(kind: String, taskId: FileTransferTaskId): String =
    "lumina_${LuminaOkio.sanitizeFileName(kind)}_${taskId.value}"

internal fun transferFileLeaf(name: String): String = name.substringAfterLast('/').substringAfterLast('\\')
    .map { if (it.code < 32 || it in "<>:\"|?*") '_' else it }.joinToString("")
    .takeIf { it.isNotBlank() && it != "." && it != ".." } ?: "upload.bin"

/** Capability minted only for a file this process staged. No caller path authorizes deletion. */
internal class StagedTransferLease internal constructor(val path: Path, val directory: Path)

private data class StagedTransferRecord(val lease: StagedTransferLease, var claimed: Boolean = false)
private val stagingLock = Mutex()
private val stagedTransfers = mutableMapOf<String, StagedTransferRecord>()
private const val STAGE_MARKER = ".lumina-transfer-owner"

/** Null means an original source: it must never be deleted. A second claim is rejected. */
internal suspend fun claimStagedTransfer(path: String): StagedTransferLease? = stagingLock.withLock {
    val record = stagedTransfers[path] ?: return@withLock null
    check(!record.claimed) { "This staged file is already being sent" }
    record.claimed = true
    record.lease
}

internal suspend fun releaseStagedTransfer(lease: StagedTransferLease): Boolean = withContext(Dispatchers.IO) {
    stagingLock.withLock {
        if (stagedTransfers[lease.path.toString()]?.lease !== lease) return@withLock false
        val removed = removeOwnedStage(lease)
        if (removed) stagedTransfers.remove(lease.path.toString())
        removed
    }
}

internal suspend fun discardUnclaimedStagedTransfer(path: String) {
    withContext(NonCancellable) {
        val lease = stagingLock.withLock {
            stagedTransfers[path]?.takeUnless { it.claimed }?.also { it.claimed = true }?.lease
        } ?: return@withContext
        releaseStagedTransfer(lease)
    }
}

/** Only the minted leaf, marker, and empty task directory are removed; unknown contents survive. */
private fun removeOwnedStage(lease: StagedTransferLease): Boolean = runCatching {
    val fs = FileSystem.SYSTEM
    if (fs.exists(lease.directory) && fs.canonicalize(lease.directory) != lease.directory) return false
    fs.delete(lease.path, mustExist = false)
    fs.delete(lease.directory / STAGE_MARKER, mustExist = false)
    runCatching { fs.delete(lease.directory, mustExist = false) }
    !fs.exists(lease.path)
}.getOrDefault(false)

internal suspend fun stagePlatformFileForTransfer(file: PlatformFile): Result<String> = stageTransfer("upload", file.name) {
    file.copyTo(PlatformFile(it.toString()))
}

suspend fun stageClipboardImageForTransfer(image: ClipboardContent.Image): Result<String> =
    stageTransfer("clipboard", image.fileName) { LuminaOkio.writeBytes(it, image.bytes).getOrThrow() }

internal suspend fun stageTransfer(
    kind: String,
    name: String,
    directory: Path = transferStagingDirectory(),
    write: suspend (Path) -> Unit,
): Result<String> {
    var lease: StagedTransferLease? = null
    return try {
        withContext(Dispatchers.IO) {
            if (directory == resolveUploadStagingDirectory().toPath()) purgeStaleStagingOnFirstUse
            val fs = FileSystem.SYSTEM
            fs.createDirectories(directory)
            val task = fs.canonicalize(directory) / stagedTransferDirectoryName(kind, newFileTransferTaskId())
            fs.createDirectory(task, mustCreate = true)
            val staged = StagedTransferLease(task / transferFileLeaf(name), task)
            lease = staged
            withContext(NonCancellable) {
                stagingLock.withLock { stagedTransfers[staged.path.toString()] = StagedTransferRecord(staged) }
            }
            fs.write(task / STAGE_MARKER) { writeUtf8(staged.path.name) }
            write(staged.path)
            Result.success(staged.path.toString())
        }
    } catch (cancelled: CancellationException) {
        withContext(NonCancellable) { lease?.let { releaseStagedTransfer(it) } }
        throw cancelled
    } catch (error: Exception) {
        lease?.let { releaseStagedTransfer(it) }
        Result.failure(error)
    }
}

private val purgeStaleStagingOnFirstUse: Unit by lazy { purgeStaleStagingFiles() }

internal fun transferStagingDirectory(): Path = resolveUploadStagingDirectory().toPath()

internal fun purgeStaleStagingFiles(maxAgeMs: Long = 24.hours.inWholeMilliseconds) {
    purgeStaleFilesIn(resolveUploadStagingDirectory().toPath(), maxAgeMs)
}

/** Recover only old task manifests in the app staging root, without following directory links. */
internal fun purgeStaleFilesIn(directory: Path, maxAgeMs: Long) {
    val fs = FileSystem.SYSTEM
    if (!fs.exists(directory)) return
    val root = fs.canonicalize(directory)
    val cutoff = Clock.System.now().toEpochMilliseconds() - maxAgeMs
    fs.list(root).forEach { task ->
        runCatching {
            val metadata = fs.metadata(task)
            if (!metadata.isDirectory ||
                metadata.symlinkTarget != null ||
                (metadata.lastModifiedAtMillis ?: return@runCatching) > cutoff
            ) {
                return@runCatching
            }
            val marker = task / STAGE_MARKER
            val markerMetadata = fs.metadataOrNull(marker) ?: return@runCatching
            if (!markerMetadata.isRegularFile ||
                markerMetadata.symlinkTarget != null ||
                (markerMetadata.size ?: 0) > 1024
            ) {
                return@runCatching
            }
            val leaf = fs.read(marker) { readUtf8() }
            if (leaf != transferFileLeaf(leaf)) return@runCatching
            removeOwnedStage(StagedTransferLease(task / leaf, task))
        }
    }
}
