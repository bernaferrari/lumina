package com.lumina.engine.files

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Completed local folders remain available independently of the network session. */
object LocalReceivedFolders {
    suspend fun open(completionToken: String): Result<ReceivedFolderSource> {
        var acquired: ReceivedFolderSource? = null
        return try {
            Result.success(
                withContext(Dispatchers.IO) {
                    openLocalReceivedFolder(completionToken).also { acquired = it }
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

    /** Retires the app's receipt and readers; never deletes a saved exported folder. */
    suspend fun forget(completionToken: String): Result<Unit> = try {
        withContext(Dispatchers.IO) { forgetLocalReceivedFolder(completionToken) }
        Result.success(Unit)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Result.failure(failure)
    }
}

internal expect fun openLocalReceivedFolder(completionToken: String): ReceivedFolderSource
internal expect fun forgetLocalReceivedFolder(completionToken: String)
