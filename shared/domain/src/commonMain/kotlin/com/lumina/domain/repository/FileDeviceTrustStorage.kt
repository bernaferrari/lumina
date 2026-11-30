package com.lumina.domain.repository

import com.lumina.domain.platform.restrictConfigFilePermissions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

/** Atomic JSON storage with a recoverable sibling temp file. */
class FileDeviceTrustStorage(private val absolutePath: String) : DeviceTrustStorage {
    private val path = absolutePath.toPath()
    private val recoveryPath = "$absolutePath.tmp".toPath()
    private val ioMutex = Mutex()

    override suspend fun read(): String? = ioMutex.withLock {
        withContext(Dispatchers.Default) { readPath(path) }
    }

    override suspend fun readRecovery(): String? = ioMutex.withLock {
        withContext(Dispatchers.Default) { readPath(recoveryPath) }
    }

    override suspend fun writeAtomic(content: String) {
        ioMutex.withLock {
            withContext(Dispatchers.Default) {
                path.parent?.let(FileSystem.SYSTEM::createDirectories)
                try {
                    FileSystem.SYSTEM.delete(recoveryPath, mustExist = false)
                    FileSystem.SYSTEM.write(recoveryPath) { writeUtf8(content) }
                    restrictConfigFilePermissions(recoveryPath.toString())
                    FileSystem.SYSTEM.atomicMove(recoveryPath, path)
                    restrictConfigFilePermissions(path.toString())
                } catch (error: Throwable) {
                    runCatching { FileSystem.SYSTEM.delete(recoveryPath, mustExist = false) }
                    throw error
                }
            }
        }
    }

    private fun readPath(candidate: Path): String? =
        if (FileSystem.SYSTEM.exists(candidate)) FileSystem.SYSTEM.read(candidate) { readUtf8() } else null
}
