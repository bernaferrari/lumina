package com.lumina.ui.platform

import android.content.Intent
import com.lumina.ui.preview.HostPreviewAndroid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File

internal actual fun canExportReceivedFile(): Boolean = true
internal actual fun receivedExportDirectory(): String = File(HostPreviewAndroid.context.cacheDir, "received-exports").absolutePath

internal actual suspend fun presentReceivedFileExport(file: ReceivedFileExportLease): Result<ReceivedFileExportOutcome> = try {
    validateReceivedExport(file)
    withContext(Dispatchers.Main) {
        check(ReceivedFileExportActivity.requests.isEmpty()) { "Close the current Save dialog and try again." }
        beginReceivedExportReading(file)
        // The reader lease can suspend; another file may have presented in the meantime.
        if (ReceivedFileExportActivity.requests.isNotEmpty()) {
            finishReceivedExportReading(file)
            error("Close the current Save dialog and try again.")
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
                request.complete(Result.failure(ReceivedFileExportFailure("Couldn't open Save or share. Try again.", failure)))
            }
        }
    }
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    Result.failure(ReceivedFileExportFailure("Couldn't open Save or share. Try again.", failure))
}
