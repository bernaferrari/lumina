package com.lumina.ui.platform

import com.lumina.engine.platform.resolveUploadStagingDirectory
import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_couldn_t_save_file_check_location
import com.lumina.ui.res.pio_replace_existing_file
import com.lumina.ui.res.pio_replace_named_file
import com.lumina.ui.res.pio_save_received_file
import com.lumina.ui.res.pio_temporary_file_may_remain
import com.lumina.ui.text.uiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import java.awt.EventQueue
import java.awt.FileDialog
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import javax.swing.JOptionPane
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal actual fun canExportReceivedFile(): Boolean = !GraphicsEnvironment.isHeadless()
internal actual fun receivedExportDirectory(): String = "${resolveUploadStagingDirectory()}/received-exports"
internal actual suspend fun presentReceivedFileExport(file: ReceivedFileExportLease): Result<ReceivedFileExportOutcome> =
    presentDesktopReceivedFileExport(file)

/** The chooser selects a local destination; the shared exporter supplied the authentic snapshot. */
internal suspend fun presentDesktopReceivedFileExport(
    file: ReceivedFileExportLease,
    choose: suspend (String) -> Path? = ::chooseReceivedFileSaveDestination,
    confirmReplace: suspend (String) -> Boolean = ::confirmReceivedFileReplacement,
    copiedChunk: suspend (Long) -> Unit = {},
): Result<ReceivedFileExportOutcome> {
    var reading = false
    try {
        validateReceivedExport(file)
        beginReceivedExportReading(file)
        reading = true
        val chosen = choose(file.path.name) ?: return Result.success(ReceivedFileExportOutcome.Cancelled)
        val destination = withContext(Dispatchers.IO) { DesktopSaveDestination.capture(chosen) }
        if (destination.existing != null && !confirmReplace(destination.path.fileName.toString())) {
            return Result.success(ReceivedFileExportOutcome.Cancelled)
        }
        copyReceivedFileToDesktop(file, destination, copiedChunk)
        return Result.success(ReceivedFileExportOutcome.Saved)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        return Result.failure(
            if (failure is ReceivedFileExportFailure) {
                failure
            } else {
                ReceivedFileExportFailure(
                    uiText(Res.string.pio_couldn_t_save_file_check_location),
                    failure,
                )
            },
        )
    } finally {
        if (reading) finishReceivedExportReading(file)
    }
}

/** Native modal work stays on the AWT event thread and cancellation disposes only this dialog. */
internal suspend fun chooseReceivedFileSaveDestination(suggestedName: String): Path? {
    val title = getString(Res.string.pio_save_received_file)
    return showSaveFileDialog(suggestedName, title)
}

internal suspend fun showSaveFileDialog(suggestedName: String, title: String): Path? = suspendCancellableCoroutine { continuation ->
    var dialog: FileDialog? = null
    continuation.invokeOnCancellation { EventQueue.invokeLater { dialog?.dispose() } }
    EventQueue.invokeLater {
        if (!continuation.isActive) return@invokeLater
        try {
            val picker = FileDialog(null as Frame?, title, FileDialog.SAVE)
            dialog = picker
            picker.file = suggestedName
            picker.isVisible = true
            val selected = picker.file?.let { Path.of(picker.directory, it).toAbsolutePath() }
            if (continuation.isActive) continuation.resume(selected)
        } catch (failure: Exception) {
            if (continuation.isActive) continuation.resumeWithException(failure)
        } finally {
            dialog?.dispose()
            dialog = null
        }
    }
}

/** FileDialog does not expose a portable overwrite decision, so replacement needs an explicit answer. */
private suspend fun confirmReceivedFileReplacement(name: String): Boolean {
    val question = getString(Res.string.pio_replace_named_file, name)
    val title = getString(Res.string.pio_replace_existing_file)
    return showReplacePrompt(question, title)
}

private suspend fun showReplacePrompt(question: String, title: String): Boolean = suspendCancellableCoroutine { continuation ->
    var dialog: java.awt.Dialog? = null
    continuation.invokeOnCancellation { EventQueue.invokeLater { dialog?.dispose() } }
    EventQueue.invokeLater {
        if (!continuation.isActive) return@invokeLater
        try {
            val pane = JOptionPane(question, JOptionPane.QUESTION_MESSAGE, JOptionPane.YES_NO_OPTION)
            val prompt = pane.createDialog(null as java.awt.Component?, title)
            dialog = prompt
            prompt.isVisible = true
            if (continuation.isActive) continuation.resume(pane.value == JOptionPane.YES_OPTION)
        } catch (failure: Exception) {
            if (continuation.isActive) continuation.resumeWithException(failure)
        } finally {
            dialog?.dispose()
            dialog = null
        }
    }
}

private data class DesktopSavedFileIdentity(val key: Any, val size: Long, val modified: FileTime)

private class DesktopSaveDestination(
    val enteredParent: Path,
    val parent: Path,
    val parentKey: Any,
    val path: Path,
    val existing: DesktopSavedFileIdentity?,
) {
    fun validate() {
        check(enteredParent.toRealPath() == parent && directoryKey(parent) == parentKey) { "Save location changed." }
        check(savedFileIdentity(path) == existing) { "The selected file changed." }
    }

    companion object {
        fun capture(chosen: Path): DesktopSaveDestination {
            require(chosen.isAbsolute && chosen.fileName != null) { "Choose a file location." }
            val enteredParent = chosen.normalize().parent ?: error("Choose a file location.")
            val parent = enteredParent.toRealPath()
            val key = directoryKey(parent)
            val path = parent.resolve(chosen.fileName.toString())
            return DesktopSaveDestination(enteredParent, parent, key, path, savedFileIdentity(path))
        }
    }
}

private fun directoryKey(path: Path): Any {
    val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    check(attrs.isDirectory && !attrs.isSymbolicLink) { "Choose a folder for this file." }
    return checkNotNull(attrs.fileKey()) { "This location cannot safely save the file. Choose another folder." }
}

private fun savedFileIdentity(path: Path): DesktopSavedFileIdentity? {
    val attrs = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        return null
    }
    check(attrs.isRegularFile && !attrs.isSymbolicLink) { "Choose a file location, not a folder or link." }
    return DesktopSavedFileIdentity(checkNotNull(attrs.fileKey()), attrs.size(), attrs.lastModifiedTime())
}

private suspend fun copyReceivedFileToDesktop(
    file: ReceivedFileExportLease,
    destination: DesktopSaveDestination,
    copiedChunk: suspend (Long) -> Unit,
) = withContext(Dispatchers.IO) {
    val source = Path.of(file.path.toString())
    check(destination.path != source && !destination.path.startsWith(Path.of(file.directory.toString()))) { "Choose another location." }
    destination.validate()
    validateReceivedExport(file)
    val stage = destination.parent.resolve(".lumina-save-${UUID.randomUUID()}.part")
    var stageKey: Any? = null
    var failure: Throwable? = null
    try {
        val attrs: Array<FileAttribute<*>> = if (Files.getFileStore(destination.parent).supportsFileAttributeView("posix")) {
            arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        } else {
            emptyArray()
        }
        FileChannel.open(stage, setOf<OpenOption>(CREATE_NEW, WRITE, NOFOLLOW_LINKS), *attrs).use { output ->
            stageKey = savedFileIdentity(stage)?.key
            check(stageKey != null) { "This location cannot safely save the file." }
            FileChannel.open(source, READ, NOFOLLOW_LINKS).use { input ->
                val buffer = ByteBuffer.allocate(65_536)
                var copied = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    buffer.clear()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    check(count.toLong() <= file.size - copied) { "Received file changed." }
                    buffer.flip()
                    while (buffer.hasRemaining()) {
                        currentCoroutineContext().ensureActive()
                        output.write(buffer)
                    }
                    copied += count
                    copiedChunk(copied)
                }
                check(copied == file.size) { "Received file is incomplete." }
            }
            output.force(true)
        }
        currentCoroutineContext().ensureActive()
        validateReceivedExport(file)
        destination.validate()
        check(savedFileIdentity(stage)?.key == stageKey && Files.size(stage) == file.size) { "Save copy changed." }
        // A new filename uses exclusive publication: a concurrent creator is never overwritten.
        // Explicit Replace permits atomic replacement of the chosen pathname, never a symlink's target.
        withContext(NonCancellable) {
            if (destination.existing == null) {
                Files.createLink(destination.path, stage)
            } else {
                Files.move(stage, destination.path, ATOMIC_MOVE, REPLACE_EXISTING)
            }
        }
    } catch (caught: Exception) {
        failure = caught
        throw caught
    } finally {
        withContext(NonCancellable) {
            val removed = runCatching {
                check(directoryKey(destination.parent) == destination.parentKey)
                val remaining = savedFileIdentity(stage)
                if (remaining == null) {
                    true
                } else {
                    check(remaining.key == stageKey)
                    Files.delete(stage)
                    true
                }
            }.getOrDefault(false)
            if (!removed) {
                throw ReceivedFileExportFailure(
                    uiText(Res.string.pio_temporary_file_may_remain),
                    failure,
                )
            }
        }
    }
}
