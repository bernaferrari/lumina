package com.lumina.ui.platform

import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_open_received_files_unavailable
import com.lumina.ui.text.uiText

actual fun canRevealReceivedFiles(): Boolean = false

actual suspend fun showReceivedFiles(): Result<Unit> =
    Result.failure(ReceivedFilesRevealFailure(uiText(Res.string.pio_open_received_files_unavailable), UnsupportedOperationException()))
