package com.luminaflex.eventlog

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path.Companion.toPath
import okio.buffer
import okio.use

class JsonlEventLogWriter(private val absolutePath: String) {
    private val filePath = absolutePath.toPath()
    private val mutex = Mutex()
    private val json =
        Json {
            encodeDefaults = false
            explicitNulls = false
        }

    suspend fun append(event: InteractionEvent) {
        val line = json.encodeToString(InteractionEvent.serializer(), event) + "\n"
        withContext(Dispatchers.Default) {
            mutex.withLock {
                filePath.parent?.let { parent ->
                    FileSystem.SYSTEM.createDirectories(parent)
                }
                FileSystem.SYSTEM.appendingSink(filePath, mustExist = false).buffer().use { sink ->
                    sink.writeUtf8(line)
                    sink.flush()
                }
            }
        }
    }

    fun logFilePath(): String = absolutePath
}
