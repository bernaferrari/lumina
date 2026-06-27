package com.luminaflex.domain.repository

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path.Companion.toPath
import com.luminaflex.domain.platform.restrictConfigFilePermissions

class FileConfigStorage(
    private val absolutePath: String,
) : ConfigStorage {
    private val filePath = absolutePath.toPath()

    override suspend fun read(): String? = withContext(Dispatchers.Default) {
        if (!FileSystem.SYSTEM.exists(filePath)) return@withContext null
        FileSystem.SYSTEM.read(filePath) { readUtf8() }
    }

    override suspend fun write(content: String) {
        withContext(Dispatchers.Default) {
            filePath.parent?.let { parent ->
                FileSystem.SYSTEM.createDirectories(parent)
            }
            FileSystem.SYSTEM.write(filePath) {
                writeUtf8(content)
            }
            restrictConfigFilePermissions(absolutePath)
        }
    }
}