package com.lumina.engine.rust

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resumeWithException

/** The native call runs on the caller's IO dispatcher. Cancellation wakes its socket. */
internal suspend fun <T> runCancellableRdpConnect(cancel: () -> Unit, connect: () -> T): T = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    if (!continuation.isActive) return@suspendCancellableCoroutine
    val result = try {
        connect()
    } catch (error: Throwable) {
        continuation.resumeWithException(error)
        return@suspendCancellableCoroutine
    }
    continuation.resume(result) { _, _, _ -> cancel() }
}
