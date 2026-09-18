package com.luminaflex.domain.repository

import com.luminaflex.domain.platform.restrictConfigFilePermissions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath

/** Atomic JSON storage with a recoverable sibling temp file. */
class FileDeviceTrustStorage(private val absolutePath: String) : DeviceTrustStorage {
    private val path = absolutePath.toPath()
    private val recoveryPath = "$absolutePath.tmp".toPath()

    override suspend fun read(): String? = withContext(Dispatchers.Default) { readPath(path) }

    override suspend fun readRecovery(): String? = withContext(Dispatchers.Default) { readPath(recoveryPath) }

    override suspend fun writeAtomic(content: String) {
        withContext(Dispatchers.Default) {
            path.parent?.let(FileSystem.SYSTEM::createDirectories)
            FileSystem.SYSTEM.delete(recoveryPath, mustExist = false)
            FileSystem.SYSTEM.write(recoveryPath) { writeUtf8(content) }
            restrictConfigFilePermissions(recoveryPath.toString())
            FileSystem.SYSTEM.atomicMove(recoveryPath, path)
            restrictConfigFilePermissions(path.toString())
        }
    }

    private fun readPath(candidate: Path): String? =
        if (FileSystem.SYSTEM.exists(candidate)) FileSystem.SYSTEM.read(candidate) { readUtf8() } else null
}
