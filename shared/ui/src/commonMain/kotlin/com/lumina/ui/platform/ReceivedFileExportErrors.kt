package com.lumina.ui.platform

import kotlinx.coroutines.CancellationException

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
