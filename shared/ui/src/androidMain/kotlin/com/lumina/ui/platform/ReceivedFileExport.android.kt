package com.lumina.ui.platform

import android.content.Intent
import com.lumina.ui.preview.HostPreviewAndroid
import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_couldn_t_open_save_or_share
import com.lumina.ui.text.uiText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File

internal actual fun canExportReceivedFile(): Boolean = true
internal actual fun receivedExportDirectory(): String = File(HostPreviewAndroid.context.cacheDir, "received-exports").absolutePath

internal actual suspend fun presentReceivedFileExport(file: ReceivedFileExportLease): Result<ReceivedFileExportOutcome> =
    receivedFileExportPresentation(uiText(Res.string.pio_couldn_t_open_save_or_share)) {
        validateReceivedExport(file)
        withContext(Dispatchers.Main) {
            requireReceivedExportPresentationAvailable(ReceivedFileExportActivity.requests.isEmpty())
            beginReceivedExportReading(file)
            // The reader lease can suspend; another file may have presented in the meantime.
            if (ReceivedFileExportActivity.requests.isNotEmpty()) {
                finishReceivedExportReading(file)
                requireReceivedExportPresentationAvailable(false)
            }
            suspendCancellableCoroutine { continuation ->
                val request = AndroidReceivedExportRequest(file, continuation)
                ReceivedFileExportActivity.requests[request.token] = request
                continuation.invokeOnCancellation { request.cancel() }
                try {
                    val context = HostPreviewAndroid.context.applicationContext
                    if (continuation.isActive) {
                        context.startActivity(
                            Intent(context, ReceivedFileExportActivity::class.java)
                                .putExtra(RECEIVED_EXPORT_REQUEST, request.token).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                } catch (failure: Exception) {
                    request.complete(Result.failure(ReceivedFileExportFailure(uiText(Res.string.pio_couldn_t_open_save_or_share), failure)))
                }
            }
        }
    }
