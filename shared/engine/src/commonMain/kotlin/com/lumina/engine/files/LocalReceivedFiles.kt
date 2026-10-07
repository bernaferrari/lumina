package com.lumina.engine.files

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Completed local files remain available independently of the network session. */
object LocalReceivedFiles {
    suspend fun open(completionToken: String): Result<ReceivedFileSource> {
        var acquired: ReceivedFileSource? = null
        return try {
            Result.success(
                withContext(Dispatchers.IO) {
                    openLocalReceivedFile(completionToken).also { acquired = it }
                },
            )
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { acquired?.close() } }
            throw cancelled
        } catch (failure: Exception) {
            withContext(NonCancellable + Dispatchers.IO) { runCatching { acquired?.close() } }
            Result.failure(failure)
        }
    }

    /** Retires the app's receipt and readers; never deletes the original received file. */
    suspend fun forget(completionToken: String): Result<Unit> = try {
        withContext(Dispatchers.IO) { forgetLocalReceivedFile(completionToken) }
        Result.success(Unit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }
}

internal expect fun openLocalReceivedFile(completionToken: String): ReceivedFileSource
internal expect fun forgetLocalReceivedFile(completionToken: String)
