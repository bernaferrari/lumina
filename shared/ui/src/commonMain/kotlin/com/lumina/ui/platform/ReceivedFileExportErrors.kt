package com.lumina.ui.platform

import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_close_current_save_dialog
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import kotlinx.coroutines.CancellationException

/** Known presentation rejections stay actionable; provider failures never become public copy. */
internal suspend fun receivedFileExportPresentation(
    fallbackMessage: UiText,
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
    if (!available) throw ReceivedFileExportFailure(uiText(Res.string.pio_close_current_save_dialog))
}
