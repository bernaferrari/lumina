package com.lumina.eventlog

import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JsonlEventLogWriterTest {
    private fun newLogPath(): String {
        val directory = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "lumina-eventlog-${Random.nextLong()}"
        return (directory / "events.jsonl").toString()
    }

    private fun cleanup(path: String) {
        FileSystem.SYSTEM.deleteRecursively(path.toPath().parent!!, mustExist = false)
    }

    @Test
    fun appendsEventsAsJsonlLines() = runBlocking {
        val path = newLogPath()
        try {
            val writer = JsonlEventLogWriter(path)
            writer.append(InteractionEvent(ts = "2026-01-01T00:00:00Z", kind = InteractionKind.ENTER, surface = "test"))
            writer.append(InteractionEvent(ts = "2026-01-01T00:00:01Z", kind = InteractionKind.EXIT, surface = "test"))

            val lines = FileSystem.SYSTEM.read(path.toPath()) { readUtf8().lines() }.filter { it.isNotBlank() }
            assertEquals(2, lines.size)
            assertTrue(lines.all { it.startsWith("{") && it.endsWith("}") })
        } finally {
            cleanup(path)
        }
    }

    @Test
    fun rotatesOnSizeCapAndKeepsAtMostThreeRolledFiles() = runBlocking {
        val path = newLogPath()
        try {
            val writer = JsonlEventLogWriter(path, maxFileBytes = 128L, maxRolledFiles = 3)
            repeat(40) { index ->
                writer.append(
                    InteractionEvent(
                        ts = "2026-01-01T00:00:00Z",
                        kind = InteractionKind.STATE,
                        surface = "test",
                        action = "tick-$index",
                        attrs = mapOf("padding" to "x".repeat(60)),
                    ),
                )
            }

            assertTrue(FileSystem.SYSTEM.exists(path.toPath()))
            val rolledSuffixes = listOf(".1", ".2", ".3")
            rolledSuffixes.forEach { suffix ->
                val rolled = (path + suffix).toPath()
                assertTrue(FileSystem.SYSTEM.exists(rolled), "expected rolled file $rolled")
                // Rolled files must still hold complete JSON lines, never a torn write.
                val text = FileSystem.SYSTEM.read(rolled) { readUtf8() }
                assertTrue(text.isNotBlank())
                assertTrue(text.endsWith("\n"))
                text.lines().filter { it.isNotBlank() }.forEach { line ->
                    assertTrue(line.startsWith("{") && line.endsWith("}"))
                }
            }
            assertFalse(FileSystem.SYSTEM.exists((path + ".4").toPath()))
        } finally {
            cleanup(path)
        }
    }
}
