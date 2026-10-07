package com.lumina.ui.platform

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Known presentation rejections stay actionable; provider failures never become public copy. */
internal suspend fun receivedFileExportPresentation(
    fallbackMessage: String,
    present: suspend () -> Result<ReceivedFileExportOutcome>,
): Result<ReceivedFileExportOutcome> = try {
    present()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: ReceivedFileExportFailure) {
    Result.failure(failure)
} catch (failure: Exception) {
    Result.failure(ReceivedFileExportFailure(fallbackMessage, failure))
}

internal fun requireReceivedExportPresentationAvailable(available: Boolean) {
    if (!available) throw ReceivedFileExportFailure("Close the current Save dialog and try again.")
}

/** Cleanup and completion outlive cancelled copy work; only confirmed removal is silent. */
internal suspend fun completeInterruptedReceivedSave(
    failure: Exception,
    removeDestination: suspend () -> Boolean,
    complete: (Result<ReceivedFileExportOutcome>) -> Unit,
) = withContext(NonCancellable) {
    val removed = try {
        removeDestination()
    } catch (_: Exception) {
        false
    }
    complete(
        when {
            !removed -> Result.failure(
                ReceivedFileExportFailure(
                    "A partial file may remain in the chosen location. Remove it there before trying again.",
                    failure,
                ),
            )
            failure is CancellationException -> Result.success(ReceivedFileExportOutcome.Cancelled)
            else -> Result.failure(ReceivedFileExportFailure("Couldn't save this file. Check free space and try again.", failure))
        },
    )
}
