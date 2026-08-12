package com.luminaflex.eventlog

import kotlinx.serialization.json.Json
import okio.FileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RuntimeHealthRecorderTest {
    @Test
    fun healthRecordExcludesSensitiveExceptionDetails() {
        val directory = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "lumina-health-${kotlin.random.Random.nextLong()}"
        val file = directory / "runtime-health.json"
        try {
            val recorder = RuntimeHealthRecorder(file.toString())
            recorder.install("test")
            recorder.recordCrash("com.example.TokenFailure_secret_host_192_168_1_2")

            val text = FileSystem.SYSTEM.read(file) { readUtf8() }
            val snapshot = Json.decodeFromString(RuntimeHealthSnapshot.serializer(), text)
            assertEquals(1, snapshot.launches)
            assertEquals(1, snapshot.crashes)
            assertEquals("TokenFailuresecrethost", snapshot.lastCrashCategory)
            assertFalse(text.contains("com.example"))
            assertFalse(text.contains("192"))
            assertFalse(text.contains("stack"))
            assertFalse(text.contains("message"))
            assertFalse(snapshot.currentRunClean)
        } finally {
            FileSystem.SYSTEM.deleteRecursively(directory, mustExist = false)
        }
    }

    @Test
    fun cleanShutdownPreservesAggregateHealth() {
        val directory = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "lumina-health-${kotlin.random.Random.nextLong()}"
        val file = directory / "runtime-health.json"
        try {
            RuntimeHealthRecorder(file.toString()).apply {
                install("desktop")
                recordCleanShutdown()
            }
            val second = RuntimeHealthRecorder(file.toString())
            second.install("desktop")
            assertEquals(2, second.snapshot()?.launches)
            assertEquals(1, second.snapshot()?.cleanShutdowns)
            assertFalse(second.snapshot()?.currentRunClean ?: true)
            assertNull(second.snapshot()?.lastCrashCategory)

            second.recordCleanShutdown()
            assertEquals(2, second.snapshot()?.cleanShutdowns)
            assertTrue(second.snapshot()?.currentRunClean == true)
        } finally {
            FileSystem.SYSTEM.deleteRecursively(directory, mustExist = false)
        }
    }
}
