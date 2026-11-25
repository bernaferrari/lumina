package com.lumina.domain.logging

import kotlin.concurrent.Volatile

enum class LogLevel {
    DEBUG,
    INFO,
    WARN,
    ERROR,
}

interface LogSink {
    fun log(level: LogLevel, tag: String, message: String, throwable: Throwable? = null)
}

/**
 * Default multiplatform log sink.
 *
 * Formats only the throwable's class name (never its message or stack trace) so exception payloads
 * cannot accidentally leak credentials, tokens, pairing links, or remote user input.
 */
object DefaultLogSink : LogSink {
    fun format(level: LogLevel, tag: String, message: String, throwable: Throwable? = null): String = if (throwable == null) {
        "[$level] [$tag] $message"
    } else {
        "[$level] [$tag] $message (${throwable::class.simpleName ?: "Throwable"})"
    }

    override fun log(level: LogLevel, tag: String, message: String, throwable: Throwable?) {
        println(format(level, tag, message, throwable))
    }
}

/** Lightweight, multiplatform structured logger with a swappable [sink] for tests and platform adapters. */
object LuminaLog {
    @Volatile
    var sink: LogSink = DefaultLogSink

    fun debug(tag: String, message: String) {
        sink.log(LogLevel.DEBUG, tag, message)
    }

    fun info(tag: String, message: String) {
        sink.log(LogLevel.INFO, tag, message)
    }

    fun warn(tag: String, message: String, throwable: Throwable? = null) {
        sink.log(LogLevel.WARN, tag, message, throwable)
    }

    fun error(tag: String, message: String, throwable: Throwable? = null) {
        sink.log(LogLevel.ERROR, tag, message, throwable)
    }
}
