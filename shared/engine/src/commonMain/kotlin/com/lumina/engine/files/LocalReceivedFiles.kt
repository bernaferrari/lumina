package com.lumina.engine.files

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** Completed local files remain available independently of the network session. */
object LocalReceivedFiles {
    private val catalog = ReceivedCatalogStore(::openPlatformReceivedCatalog)
    private val sameProcessRecovery = kotlinx.coroutines.flow.MutableStateFlow(ReceivedCatalogRecovery(loading = false))
    val durableRecoverySupported: Boolean get() = supportsDurableReceivedCatalog
    val recovery: kotlinx.coroutines.flow.StateFlow<ReceivedCatalogRecovery>
        get() = if (durableRecoverySupported) catalog.recovery else sameProcessRecovery

    /** Independent of remote connect: restore authenticated local metadata with fresh tokens. */
    suspend fun recover(): Result<Unit> = if (durableRecoverySupported) catalog.recover() else Result.success(Unit)
    suspend fun retryFinishing(): Result<Unit> = if (durableRecoverySupported) catalog.retryPending() else Result.success(Unit)
    suspend fun shutdown(): Result<Unit> = if (durableRecoverySupported) catalog.shutdown() else Result.success(Unit)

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
