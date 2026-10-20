package com.lumina.ui.platform

import com.lumina.engine.files.ReceivedFolderSource
import com.lumina.engine.protocol.FolderConfirmation
import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_couldn_t_save_folder_choose_another_location
import com.lumina.ui.text.uiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

internal enum class ReceivedFolderExportOutcome { Saved, PublishedUnconfirmed, Cancelled }
internal expect fun canExportReceivedFolder(): Boolean
internal expect suspend fun chooseReceivedFolderParent(): String?

/** Native held-parent publication consumes the authentic receipt, never reconstructed peer paths. */
@OptIn(InternalCoroutinesApi::class)
internal suspend fun exportReceivedFolder(
    source: ReceivedFolderSource,
    isAvailable: () -> Boolean,
    choose: suspend () -> String? = ::chooseReceivedFolderParent,
): Result<ReceivedFolderExportOutcome> {
    val caller = currentCoroutineContext()[Job]
    var settled: Result<ReceivedFolderExportOutcome>? = null
    try {
        if (!isAvailable()) error("This received folder is no longer available. Download it again.")
        withContext(Dispatchers.IO) { source.validate() }
        val parent = choose() ?: return Result.success(ReceivedFolderExportOutcome.Cancelled)
        // Cancellation retires the actual native reader immediately while the
        // same owned coroutine continues to await the blocking IO and cleanup.
        val revocation = caller?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { failure ->
            if (failure is CancellationException) runCatching { source.close() }
        }
        try {
            withContext(NonCancellable + Dispatchers.IO) {
                settled = if (caller?.isActive == false || !isAvailable()) {
                    Result.success(ReceivedFolderExportOutcome.Cancelled)
                } else {
                    try {
                        val saved = source.saveTo(parent, source.name)
                        Result.success(
                            when (saved.confirmation) {
                                FolderConfirmation.Confirmed -> ReceivedFolderExportOutcome.Saved
                                FolderConfirmation.PublishedUnconfirmed -> ReceivedFolderExportOutcome.PublishedUnconfirmed
                            },
                        )
                    } catch (failure: Exception) {
                        Result.failure(
                            ReceivedFileExportFailure(
                                uiText(Res.string.pio_couldn_t_save_folder_choose_another_location),
                                failure,
                            ),
                        )
                    }
                }
                // Store genuine publication BEFORE returning across the caller's
                // cancelled context; withContext may discard its return value.
            }
        } finally {
            revocation?.dispose()
        }
        return settled ?: error("Folder Save did not settle")
    } catch (cancelled: CancellationException) {
        return settled ?: Result.success(ReceivedFolderExportOutcome.Cancelled)
    } catch (failure: Exception) {
        return Result.failure(
            ReceivedFileExportFailure(uiText(Res.string.pio_couldn_t_save_folder_choose_another_location), failure),
        )
    } finally {
        // Keep the cleanup's dispatcher return inside a non-cancelled job too;
        // otherwise prompt cancellation could replace a known Saved return.
        withContext(NonCancellable) {
            withContext(Dispatchers.IO) { runCatching { source.close() } }
        }
    }
}
