package com.luminaflex.engine.rust

/**
 * Typed failure from the Lumina Rust FFI layer.
 * JVM/Android: wraps UniFFI [LuminaFfiException].
 * iOS: wraps NSError descriptions from [LuminaFfiBridge].
 */
class FfiException(
    message: String,
    val code: String? = null,
    cause: Throwable? = null,
) : Exception(message, cause)