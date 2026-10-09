package com.lumina.ui.platform

import com.lumina.engine.platform.resolveIncomingDirectory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Paths

actual fun canRevealReceivedFiles(): Boolean = Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)

actual suspend fun showReceivedFiles(): Result<Unit> = withContext(Dispatchers.IO) {
    revealConfiguredReceivedFiles(openDirectory = { directory ->
        check(canRevealReceivedFiles()) { "Your file manager is unavailable. Try again after opening it." }
        Desktop.getDesktop().open(directory)
    })
}

/** The provider is the normal engine resolver in production; injection avoids launching the OS in tests. */
internal fun revealConfiguredReceivedFiles(
    directoryProvider: () -> String = ::resolveIncomingDirectory,
    openDirectory: (File) -> Unit,
): Result<Unit> = try {
    val directory = Paths.get(directoryProvider()).toAbsolutePath().normalize()
    check(Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
        "The received-files folder is unavailable. Try downloading the file again."
    }
    openDirectory(directory.toFile())
    Result.success(Unit)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Exception) {
    Result.failure(IllegalStateException("Couldn’t open received files. Check your file manager and try again.", error))
}
