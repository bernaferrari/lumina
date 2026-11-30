package com.lumina.domain.repository

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FileConfigStorageTest {
    private fun newStoragePath(): Path {
        val directory = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "lumina-config-${Random.nextLong()}"
        return directory / "config.json"
    }

    @Test
    fun writePersistsContentAndLeavesNoTempFileBehind() = runBlocking {
        val path = newStoragePath()
        val storage = FileConfigStorage(path.toString())
        try {
            storage.write("{\"theme\":\"dark\"}")

            assertEquals("{\"theme\":\"dark\"}", storage.read())
            assertFalse(FileSystem.SYSTEM.exists(("$path.tmp").toPath()))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(path.parent!!, mustExist = false)
        }
    }

    @Test
    fun writeReplacesPreviousContentAtomically() = runBlocking {
        val path = newStoragePath()
        val storage = FileConfigStorage(path.toString())
        try {
            storage.write("first-payload")
            storage.write("second-payload")

            assertEquals("second-payload", storage.read())
            assertFalse(FileSystem.SYSTEM.exists(("$path.tmp").toPath()))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(path.parent!!, mustExist = false)
        }
    }

    @Test
    fun quarantineCorruptMovesFileAsideAndClearsPrimary() = runBlocking {
        val path = newStoragePath()
        val storage = FileConfigStorage(path.toString())
        try {
            storage.write("{not-json")

            storage.quarantineCorrupt()

            assertNull(storage.read())
            val backup = ("$path.corrupt.bak").toPath()
            assertTrue(FileSystem.SYSTEM.exists(backup))
            assertEquals("{not-json", FileSystem.SYSTEM.read(backup) { readUtf8() })
        } finally {
            FileSystem.SYSTEM.deleteRecursively(path.parent!!, mustExist = false)
        }
    }

    @Test
    fun quarantineCorruptIsANoopWithoutAFile() = runBlocking {
        val path = newStoragePath()
        val storage = FileConfigStorage(path.toString())
        try {
            storage.quarantineCorrupt()

            assertNull(storage.read())
            assertFalse(FileSystem.SYSTEM.exists(("$path.corrupt.bak").toPath()))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(path.parent!!, mustExist = false)
        }
    }

    @Test
    fun concurrentWritesAreSerializedAndLeaveValidContent() = runBlocking {
        val path = newStoragePath()
        val storage = FileConfigStorage(path.toString())
        try {
            coroutineScope {
                val writes = (0 until 16).map { worker ->
                    async {
                        repeat(10) { iteration ->
                            storage.write("worker-$worker-iteration-$iteration")
                        }
                    }
                }
                writes.forEach { it.await() }
            }

            val finalContent = storage.read()
            assertTrue(finalContent?.matches(Regex("""worker-\d+-iteration-9""")) == true)
            assertFalse(FileSystem.SYSTEM.exists(("$path.tmp").toPath()))
        } finally {
            FileSystem.SYSTEM.deleteRecursively(path.parent!!, mustExist = false)
        }
    }
}
