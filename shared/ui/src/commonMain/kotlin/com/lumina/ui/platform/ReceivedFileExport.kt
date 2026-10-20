package com.lumina.ui.platform

import com.lumina.engine.files.ReceivedFileSource
import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_close_current_save_dialog
import com.lumina.ui.res.pio_couldn_t_prepare_received_file
import com.lumina.ui.res.pio_this_received_file_no_longer_available
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer
import okio.use
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

internal expect fun canExportReceivedFile(): Boolean
internal expect fun receivedExportDirectory(): String
internal expect suspend fun presentReceivedFileExport(file: ReceivedFileExportLease): Result<ReceivedFileExportOutcome>

internal enum class ReceivedFileExportOutcome { HandedOff, Saved, Cancelled }

/** A Save rejection whose [text] is shown to the user. */
internal class ReceivedFileExportFailure(val text: UiText, cause: Throwable? = null) : IllegalStateException(text.toString(), cause)

/** Minted only after a complete, validated copy from an authentic receive descriptor. */
internal class ReceivedFileExportLease internal constructor(val path: Path, val directory: Path, val size: Long)
private val exportLock = Mutex()
private val preparationSlots = Semaphore(2)
private const val MAX_ACTIVE_EXPORTS = 4
private class ExportRecord(var nativeReaderActive: Boolean = false, var retired: Boolean = false, var handedOff: Boolean = false)
private val exports = mutableMapOf<ReceivedFileExportLease, ExportRecord>()
private const val EXPORT_MARKER = ".lumina-received-export-owner"
private const val EXPORT_CHUNK_BYTES = 65_536

internal suspend fun stageReceivedFileForExport(
    source: ReceivedFileSource,
    isAvailable: () -> Boolean,
    directory: Path = receivedExportDirectory().toPath(),
    fs: FileSystem = FileSystem.SYSTEM,
): Result<ReceivedFileExportLease> {
    var task: Path? = null
    var partialLeaf: Path? = null
    var minted: ReceivedFileExportLease? = null
    try {
        return preparationSlots.withPermit {
            withContext(Dispatchers.IO) {
                if (!isAvailable()) throw ReceivedFileExportFailure(uiText(Res.string.pio_this_received_file_no_longer_available))
                require(source.size >= 0) { "Received file is too large." }
                source.validate()
                fs.createDirectories(directory)
                val root = fs.canonicalize(directory)
                purgeReceivedExports(root, fs)
                val owned = root / stagedTransferDirectoryName("received", newFileTransferTaskId())
                fs.createDirectory(owned, mustCreate = true)
                task = owned
                val leaf = receivedExportFileLeaf(source.name)
                    .takeUnless { it.equals(EXPORT_MARKER, ignoreCase = true) } ?: "received.bin"
                val path = owned / leaf
                var copied = 0L
                val sink = fs.sink(path, mustCreate = true)
                partialLeaf = path
                sink.buffer().use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        if (!isAvailable()) throw ReceivedFileExportFailure(uiText(Res.string.pio_this_received_file_no_longer_available))
                        val chunk = source.readChunk(EXPORT_CHUNK_BYTES)
                        check(chunk.size <= EXPORT_CHUNK_BYTES && chunk.size.toLong() <= source.size - copied) {
                            "Couldn’t prepare this received file."
                        }
                        if (chunk.isEmpty()) break
                        output.write(chunk)
                        copied += chunk.size
                    }
                    check(copied == source.size) { "Received file is incomplete. Download it again." }
                    source.validate()
                    if (!isAvailable()) throw ReceivedFileExportFailure(uiText(Res.string.pio_this_received_file_no_longer_available))
                }
                fs.write(owned / EXPORT_MARKER) { writeUtf8(leaf) }
                val lease = ReceivedFileExportLease(path, owned, copied)
                withContext(NonCancellable) {
                    exportLock.withLock {
                        if (exports.size >=
                            MAX_ACTIVE_EXPORTS
                        ) {
                            throw ReceivedFileExportFailure(uiText(Res.string.pio_close_current_save_dialog))
                        }
                        exports[lease] = ExportRecord()
                        minted = lease
                    }
                }
                Result.success(lease)
            }
        }
    } catch (cancelled: CancellationException) {
        withContext(NonCancellable + Dispatchers.IO) {
            minted?.let { retireReceivedExport(it) } ?: task?.let { removeExportTask(it, fs, partialLeaf) }
        }
        throw cancelled
    } catch (failure: Exception) {
        withContext(NonCancellable + Dispatchers.IO) {
            minted?.let { retireReceivedExport(it) } ?: task?.let { removeExportTask(it, fs, partialLeaf) }
        }
        return Result.failure(
            if (failure is ReceivedFileExportFailure) {
                failure
            } else {
                ReceivedFileExportFailure(
                    uiText(Res.string.pio_couldn_t_prepare_received_file),
                    failure,
                )
            },
        )
    } finally {
        withContext(NonCancellable + Dispatchers.IO) { runCatching { source.close() } }
    }
}

/** Native consumers accept this minted lease, not an arbitrary file supplied by a peer. */
internal suspend fun validateReceivedExport(lease: ReceivedFileExportLease) = withContext(Dispatchers.IO) {
    exportLock.withLock {
        check(exports[lease]?.retired == false) { "Select the received file again." }
        val fs = FileSystem.SYSTEM
        val directory = fs.metadata(lease.directory)
        val file = fs.metadata(lease.path)
        check(
            directory.isDirectory &&
                directory.symlinkTarget == null &&
                fs.canonicalize(lease.directory) == lease.directory &&
                file.isRegularFile &&
                file.symlinkTarget == null &&
                file.size == lease.size &&
                fs.canonicalize(lease.path) == lease.path,
        ) {
            "Received file is no longer available. Download it again."
        }
    }
}

internal suspend fun retireReceivedExport(lease: ReceivedFileExportLease, keepForShareReader: Boolean = false) =
    withContext(NonCancellable + Dispatchers.IO) {
        exportLock.withLock {
            val record = exports[lease] ?: return@withLock
            record.retired = true
            if (record.nativeReaderActive) return@withLock
            exports.remove(lease)
            // Android's receiving app reads asynchronously; a successful chooser launch cannot acknowledge completion.
            if (!keepForShareReader && !record.handedOff) removeExportTask(lease.directory, FileSystem.SYSTEM)
        }
    }

/** Only a local export task's marker and named leaf may be removed. Unknown contents survive. */
private fun removeExportTask(task: Path, fs: FileSystem, partialLeaf: Path? = null) {
    runCatching {
        val meta = fs.metadataOrNull(task) ?: return
        if (!meta.isDirectory || meta.symlinkTarget != null || fs.canonicalize(task) != task) return
        val marker = task / EXPORT_MARKER
        val markerMeta = fs.metadataOrNull(marker)
        val entries = fs.list(task)
        if (markerMeta == null) {
            // Incomplete preparation has no external readers. Delete only our one newly created leaf.
            if (entries.any { it != partialLeaf }) return
            partialLeaf?.let { entry ->
                val item = fs.metadataOrNull(entry)
                if (item != null && (!item.isRegularFile || item.symlinkTarget != null)) return
                fs.delete(entry, mustExist = false)
            }
        } else {
            if (!markerMeta.isRegularFile || markerMeta.symlinkTarget != null || (markerMeta.size ?: 0) > 512) return
            val leaf = fs.read(marker) { readUtf8() }
            if (leaf != transferFileLeaf(leaf) || entries.any { it != marker && it != task / leaf }) return
            val path = task / leaf
            val file = fs.metadataOrNull(path)
            if (file != null && (!file.isRegularFile || file.symlinkTarget != null)) return
            fs.delete(path, mustExist = false)
            fs.delete(marker)
        }
        fs.delete(task, mustExist = false)
    }
}

/** Expired chooser snapshots live only in this private cache, never in the original incoming folder. */
private suspend fun purgeReceivedExports(directory: Path, fs: FileSystem) {
    val protectedTasks = exportLock.withLock { exports.keys.map { it.directory }.toSet() }
    val cutoff = Clock.System.now().toEpochMilliseconds() - 24.hours.inWholeMilliseconds
    fs.list(directory).forEach { task ->
        val meta = fs.metadataOrNull(task) ?: return@forEach
        if (task !in protectedTasks &&
            task.name.startsWith("lumina_received_") &&
            (meta.lastModifiedAtMillis ?: Long.MAX_VALUE) < cutoff &&
            fs.exists(task / EXPORT_MARKER)
        ) {
            removeExportTask(task, fs)
        }
    }
}

internal suspend fun exportReceivedFileSnapshot(
    source: ReceivedFileSource,
    isAvailable: () -> Boolean,
    present: suspend (ReceivedFileExportLease) -> Result<ReceivedFileExportOutcome> = ::presentReceivedFileExport,
    directory: Path = receivedExportDirectory().toPath(),
): Result<ReceivedFileExportOutcome> {
    val lease = stageReceivedFileForExport(source, isAvailable, directory).getOrElse { return Result.failure(it) }
    var keepForReader = false
    try {
        if (!isAvailable()) throw ReceivedFileExportFailure(uiText(Res.string.pio_this_received_file_no_longer_available))
        val result = present(lease)
        keepForReader = result.getOrNull() == ReceivedFileExportOutcome.HandedOff
        if (keepForReader) markReceivedExportHandedOff(lease)
        return result
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        return Result.failure(failure)
    } finally {
        retireReceivedExport(lease, keepForShareReader = keepForReader)
    }
}

/** Persist a successful OS handoff before resuming its caller; cancellation cannot retract the granted stream. */
internal suspend fun markReceivedExportHandedOff(lease: ReceivedFileExportLease) = withContext(NonCancellable) {
    exportLock.withLock {
        val record = exports[lease] ?: error("Received export is unavailable.")
        record.handedOff = true
    }
}

/** Native pickers keep their snapshot while an OS copy/dismissal is in flight. */
internal suspend fun beginReceivedExportReading(lease: ReceivedFileExportLease) = exportLock.withLock {
    val record = exports[lease]
    check(record != null && !record.retired) { "Select the received file again." }
    record.nativeReaderActive = true
}

internal suspend fun finishReceivedExportReading(lease: ReceivedFileExportLease) = withContext(NonCancellable + Dispatchers.IO) {
    exportLock.withLock {
        val record = exports[lease] ?: return@withLock
        record.nativeReaderActive = false
        if (record.retired) {
            exports.remove(lease)
            if (!record.handedOff) removeExportTask(lease.directory, FileSystem.SYSTEM)
        }
    }
}
