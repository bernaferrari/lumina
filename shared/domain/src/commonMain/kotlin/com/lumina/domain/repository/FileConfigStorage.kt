package com.lumina.domain.repository

import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.logging.LuminaLog
import com.lumina.domain.platform.restrictConfigFilePermissions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.FileSystem
import okio.Path.Companion.toPath

/**
 * Optional [ConfigStorage] capability: file-backed implementations can quarantine a
 * corrupt persisted payload (best-effort rename to a sibling backup) so the evidence
 * stays recoverable while a fresh file is written.
 */
interface CorruptConfigQuarantine {
    /** Best-effort rename of the persisted file aside, e.g. to `<path>.corrupt.bak`. */
    suspend fun quarantineCorrupt()
}

/** Atomic text storage: writes go to a temp file, get permission-restricted, then atomically replace the target. */
class FileConfigStorage(private val absolutePath: String) :
    ConfigStorage,
    CorruptConfigQuarantine {
    private val filePath = absolutePath.toPath()
    private val tempPath = "$absolutePath.tmp".toPath()
    private val quarantinePath = "$absolutePath.corrupt.bak".toPath()
    private val ioMutex = Mutex()

    override suspend fun read(): String? = ioMutex.withLock {
        withContext(Dispatchers.Default) {
            if (!FileSystem.SYSTEM.exists(filePath)) return@withContext null
            FileSystem.SYSTEM.read(filePath) { readUtf8() }
        }
    }

    override suspend fun write(content: String) {
        ioMutex.withLock {
            withContext(Dispatchers.Default) {
                filePath.parent?.let(FileSystem.SYSTEM::createDirectories)
                try {
                    FileSystem.SYSTEM.delete(tempPath, mustExist = false)
                    FileSystem.SYSTEM.write(tempPath) { writeUtf8(content) }
                    restrictConfigFilePermissions(tempPath.toString())
                    FileSystem.SYSTEM.atomicMove(tempPath, filePath)
                    restrictConfigFilePermissions(filePath.toString())
                } catch (error: Throwable) {
                    runCatching { FileSystem.SYSTEM.delete(tempPath, mustExist = false) }
                    throw error
                }
            }
        }
    }

    override suspend fun quarantineCorrupt() {
        ioMutex.withLock {
            withContext(Dispatchers.Default) {
                if (!FileSystem.SYSTEM.exists(filePath)) return@withContext
                val moved =
                    suspendRunCatching {
                        FileSystem.SYSTEM.delete(quarantinePath, mustExist = false)
                        FileSystem.SYSTEM.atomicMove(filePath, quarantinePath)
                    }.onFailure { error ->
                        LuminaLog.warn(
                            "FileConfigStorage",
                            "Could not quarantine corrupt config at $absolutePath; leaving it in place.",
                            error,
                        )
                    }.isSuccess
                if (moved) {
                    LuminaLog.warn("FileConfigStorage", "Corrupt config moved to $quarantinePath; keeping defaults.")
                }
            }
        }
    }
}
