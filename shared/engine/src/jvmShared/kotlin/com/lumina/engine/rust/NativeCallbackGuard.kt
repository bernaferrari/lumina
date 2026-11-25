package com.lumina.engine.rust

import com.lumina.domain.logging.LuminaLog
import java.util.concurrent.atomic.AtomicLong

/**
 * Receives exceptions thrown by Kotlin code running inside a UniFFI callback.
 *
 * UniFFI converts an exception escaping a callback implementation into a Rust
 * panic on the native pump thread. That used to kill the pump and freeze video
 * while the session still looked connected. Every callback therefore delivers
 * through [guard]: the failure is reported here and nothing is rethrown into
 * Rust, so the pump keeps running and the next event is delivered.
 */
internal fun interface NativeCallbackFailureSink {
    fun onCallbackFailure(callback: String, error: Throwable)
}

/** Default sink: counts failures and logs a bounded sample of them. */
internal object NativeCallbackFailures : NativeCallbackFailureSink {
    private val failures = AtomicLong()

    /** Failures observed since process start, for diagnostics and tests. */
    val total: Long get() = failures.get()

    override fun onCallbackFailure(callback: String, error: Throwable) {
        val count = failures.incrementAndGet()
        // A consumer that fails on every frame must not flood the log.
        if (count <= LOGGED_FAILURES || count % LOG_EVERY == 0L) {
            LuminaLog.error(
                "NativeCallback",
                "$callback failed (failure #$count); the event was dropped and delivery continues",
                error,
            )
        }
    }

    private const val LOGGED_FAILURES = 10L
    private const val LOG_EVERY = 1_000L
}

/** Run one callback delivery; never lets a Kotlin exception reach Rust. */
internal inline fun NativeCallbackFailureSink.guard(callback: String, deliver: () -> Unit) {
    try {
        deliver()
    } catch (error: Throwable) {
        if (error is InterruptedException) Thread.currentThread().interrupt()
        try {
            onCallbackFailure(callback, error)
        } catch (_: Throwable) {
            // Reporting is best effort; it must not throw into the native thread either.
        }
    }
}
