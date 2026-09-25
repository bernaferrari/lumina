package com.lumina.eventlog

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okio.BufferedSink
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.buffer

class JsonlEventLogWriter(
    private val absolutePath: String,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val maxRolledFiles: Int = DEFAULT_MAX_ROLLED_FILES,
) {
    private val filePath = absolutePath.toPath()
    private val mutex = Mutex()
    private val json =
        Json {
            encodeDefaults = false
            explicitNulls = false
        }

    /** Cached sink guarded by [mutex]; recreated only on rotation. */
    private var sink: BufferedSink? = null
    private var writtenBytes = 0L

    suspend fun append(event: InteractionEvent) {
        val line = (json.encodeToString(InteractionEvent.serializer(), event) + "\n").encodeToByteArray()
        withContext(Dispatchers.Default) {
            mutex.withLock {
                filePath.parent?.let { parent ->
                    FileSystem.SYSTEM.createDirectories(parent)
                }
                if (currentSizeLocked() + line.size > maxFileBytes) {
                    rotateLocked()
                }
                val current = openSinkLocked()
                current.write(line)
                current.flush()
                writtenBytes += line.size
            }
        }
    }

    fun logFilePath(): String = absolutePath

    private fun openSinkLocked(): BufferedSink {
        sink?.let { return it }
        writtenBytes = FileSystem.SYSTEM.metadataOrNull(filePath)?.size ?: 0L
        return FileSystem.SYSTEM.appendingSink(filePath, mustExist = false).buffer().also { sink = it }
    }

    /** Tracked while the sink is open; falls back to the on-disk size before the first append. */
    private fun currentSizeLocked(): Long = if (sink != null) writtenBytes else FileSystem.SYSTEM.metadataOrNull(filePath)?.size ?: 0L

    /**
     * Rolls the active file onto the `.1` suffix, shifting older rolls up (`.1` → `.2` → `.3`)
     * and dropping anything past [maxRolledFiles], so the log stays bounded on disk.
     */
    private fun rotateLocked() {
        sink?.close()
        sink = null
        (maxRolledFiles downTo 2).forEach { index ->
            val from = rolledPath(index - 1)
            if (FileSystem.SYSTEM.exists(from)) {
                FileSystem.SYSTEM.atomicMove(from, rolledPath(index))
            }
        }
        if (FileSystem.SYSTEM.exists(filePath)) {
            FileSystem.SYSTEM.atomicMove(filePath, rolledPath(1))
        }
        writtenBytes = 0L
    }

    private fun rolledPath(index: Int): Path = "$absolutePath.$index".toPath()

    private companion object {
        const val DEFAULT_MAX_FILE_BYTES: Long = 5L * 1024 * 1024
        const val DEFAULT_MAX_ROLLED_FILES = 3
    }
}
