package com.lumina.domain.coroutines

import kotlinx.coroutines.CancellationException

/**
 * Coroutine-safe equivalent of [runCatching]: wraps non-cancellation failures into
 * [Result.failure] while always rethrowing [CancellationException] so structured
 * concurrency cancellation is never swallowed.
 */
inline fun <R> suspendRunCatching(block: () -> R): Result<R> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Throwable) {
    Result.failure(error)
}

/**
 * Receiver-form coroutine-safe equivalent of [runCatching]: always rethrows
 * [CancellationException] while wrapping other failures into [Result.failure].
 */
inline fun <T, R> T.suspendRunCatching(block: T.() -> R): Result<R> = try {
    Result.success(block())
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: Throwable) {
    Result.failure(error)
}
