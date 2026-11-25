package com.lumina.domain.logging

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame

class LuminaLogTest {
    private data class Entry(val level: LogLevel, val tag: String, val message: String, val throwable: Throwable?)

    @AfterTest
    fun restoreDefaultSink() {
        LuminaLog.sink = DefaultLogSink
    }

    @Test
    fun routesAllLevelsToConfiguredSink() {
        val entries = mutableListOf<Entry>()
        LuminaLog.sink =
            object : LogSink {
                override fun log(level: LogLevel, tag: String, message: String, throwable: Throwable?) {
                    entries += Entry(level, tag, message, throwable)
                }
            }
        val warnError = IllegalArgumentException("bad-input")
        val fatalError = IllegalStateException("boom")

        LuminaLog.debug("Sync", "checking state")
        LuminaLog.info("Sync", "connected")
        LuminaLog.warn("Sync", "retrying", warnError)
        LuminaLog.error("Sync", "failed", fatalError)

        assertEquals(4, entries.size)
        assertEquals(Entry(LogLevel.DEBUG, "Sync", "checking state", null), entries[0])
        assertEquals(Entry(LogLevel.INFO, "Sync", "connected", null), entries[1])
        assertEquals(LogLevel.WARN, entries[2].level)
        assertEquals("Sync", entries[2].tag)
        assertEquals("retrying", entries[2].message)
        assertSame(warnError, entries[2].throwable)
        assertEquals(LogLevel.ERROR, entries[3].level)
        assertEquals("Sync", entries[3].tag)
        assertEquals("failed", entries[3].message)
        assertSame(fatalError, entries[3].throwable)
    }

    @Test
    fun defaultSinkFormatsWithoutThrowable() {
        assertEquals(
            "[INFO] [Config] loaded defaults",
            DefaultLogSink.format(LogLevel.INFO, "Config", "loaded defaults"),
        )
    }

    @Test
    fun defaultSinkFormatsThrowableClassNameWithoutLeakingMessage() {
        val secretPayload = "pairing-secret-token-xyz"
        val formatted =
            DefaultLogSink.format(
                LogLevel.ERROR,
                "Auth",
                "handshake failed",
                IllegalStateException("token=$secretPayload"),
            )

        assertEquals("[ERROR] [Auth] handshake failed (IllegalStateException)", formatted)
        assertFalse(formatted.contains(secretPayload))
    }
}
