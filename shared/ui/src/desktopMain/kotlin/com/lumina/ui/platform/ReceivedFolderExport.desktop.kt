package com.lumina.ui.platform

import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_save_folder_into
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.compose.resources.getString
import java.awt.Component
import java.awt.EventQueue
import java.awt.GraphicsEnvironment
import java.nio.file.Path
import javax.swing.JDialog
import javax.swing.JFileChooser
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal actual fun canExportReceivedFolder(): Boolean =
    !GraphicsEnvironment.isHeadless() && !System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

internal actual suspend fun chooseReceivedFolderParent(): String? =
    chooseLocalFolder(getString(Res.string.pio_save_folder_into))?.toString()

/** Directory selection returns only an existing user-chosen parent; Rust owns no-overwrite publication. */
internal suspend fun chooseLocalFolder(title: String): Path? = suspendCancellableCoroutine { continuation ->
    var dialog: JDialog? = null
    continuation.invokeOnCancellation { EventQueue.invokeLater { dialog?.dispose() } }
    EventQueue.invokeLater {
        if (!continuation.isActive) return@invokeLater
        try {
            val chooser = object : JFileChooser() {
                override fun createDialog(parent: Component?): JDialog = super.createDialog(parent).also { dialog = it }
            }
            chooser.dialogTitle = title
            chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            chooser.isAcceptAllFileFilterUsed = false
            val accepted = chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION
            val selected = if (accepted) chooser.selectedFile?.toPath()?.toAbsolutePath() else null
            if (continuation.isActive) continuation.resume(selected)
        } catch (failure: Exception) {
            if (continuation.isActive) continuation.resumeWithException(failure)
        } finally {
            dialog?.dispose()
            dialog = null
        }
    }
}
