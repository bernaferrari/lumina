package com.lumina.engine.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Native admission may finish while its dispatched result is being cancelled. */
internal suspend fun nativeFileTransferAdmission(
    checkAdmission: () -> Unit,
    admit: () -> String,
    cancel: (String) -> Unit,
    prepare: suspend () -> Unit = {},
): Result<FileTransferHandle> {
    var admittedId: String? = null
    return try {
        currentCoroutineContext().ensureActive()
        checkAdmission()
        prepare()
        currentCoroutineContext().ensureActive()
        checkAdmission()
        val id = withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            checkAdmission()
            admit().also { admittedId = it }
        }
        currentCoroutineContext().ensureActive()
        Result.success(FileTransferHandle(id, 0))
    } catch (cancelled: CancellationException) {
        withContext(NonCancellable + Dispatchers.IO) {
            admittedId?.let { id ->
                try {
                    cancel(id)
                } catch (error: Exception) {
                    cancelled.addSuppressed(error)
                }
            }
        }
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }
}
