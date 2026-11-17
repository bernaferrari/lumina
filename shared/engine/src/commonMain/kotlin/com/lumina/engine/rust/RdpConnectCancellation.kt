package com.lumina.engine.rust

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resumeWithException

/** The native call runs on the caller's IO dispatcher. Cancellation wakes its socket. */
internal suspend fun runCancellableRdpConnect(cancel: () -> Unit, connect: () -> ULong): ULong =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        if (!continuation.isActive) return@suspendCancellableCoroutine
        val generation = try {
            connect()
        } catch (error: Throwable) {
            continuation.resumeWithException(error)
            return@suspendCancellableCoroutine
        }
        continuation.resume(generation) { _, _, _ -> cancel() }
    }
