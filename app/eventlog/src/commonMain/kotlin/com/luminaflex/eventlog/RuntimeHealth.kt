package com.luminaflex.eventlog

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.time.Clock

/**
 * Privacy-safe aggregate health record for distinguishing clean exits from crashes.
 * Messages, stack traces, paths, identities, endpoints, and session data are excluded.
 */
@Serializable
data class RuntimeHealthSnapshot(
    val schema: Int = 1,
    val product: String = "LuminaFlex",
    val platform: String,
    val launches: Long,
    val cleanShutdowns: Long,
    val crashes: Long,
    val currentRunClean: Boolean,
    val lastLaunchUtc: String,
    val lastCleanShutdownUtc: String? = null,
    val lastCrashUtc: String? = null,
    val lastCrashCategory: String? = null,
)

class RuntimeHealthRecorder(private val absolutePath: String = resolveRuntimeHealthPath()) {
    private val filePath = absolutePath.toPath()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val lock = RuntimeHealthLock()
    private var installed = false
    private var crashHookInstalled = false

    fun install(platform: String) {
        val needsCrashHook = lock.withLock {
            if (installed) return@withLock false
            val previous = readSnapshot()
            writeSnapshot(
                RuntimeHealthSnapshot(
                    platform = platform,
                    launches = (previous?.launches ?: 0) + 1,
                    cleanShutdowns = previous?.cleanShutdowns ?: 0,
                    crashes = previous?.crashes ?: 0,
                    currentRunClean = false,
                    lastLaunchUtc = nowIso(),
                    lastCleanShutdownUtc = previous?.lastCleanShutdownUtc,
                    lastCrashUtc = previous?.lastCrashUtc,
                    lastCrashCategory = previous?.lastCrashCategory,
                ),
            )
            installed = true
            if (crashHookInstalled) {
                false
            } else {
                crashHookInstalled = true
                true
            }
        }
        if (needsCrashHook) installRuntimeCrashHook(this)
    }

    fun recordCrash(category: String) {
        lock.withLock {
            val current = readSnapshot() ?: return@withLock
            writeSnapshot(
                current.copy(
                    crashes = current.crashes + 1,
                    currentRunClean = false,
                    lastCrashUtc = nowIso(),
                    lastCrashCategory = sanitizeCategory(category),
                ),
            )
        }
    }

    fun recordCleanShutdown() {
        lock.withLock {
            if (!installed) return@withLock
            val current = readSnapshot() ?: return@withLock
            writeSnapshot(
                current.copy(
                    cleanShutdowns = current.cleanShutdowns + 1,
                    currentRunClean = true,
                    lastCleanShutdownUtc = nowIso(),
                ),
            )
            installed = false
        }
    }

    fun healthFilePath(): String = absolutePath

    internal fun snapshot(): RuntimeHealthSnapshot? = lock.withLock { readSnapshot() }

    private fun readSnapshot(): RuntimeHealthSnapshot? = runCatching {
        if (!FileSystem.SYSTEM.exists(filePath)) return null
        json.decodeFromString(
            RuntimeHealthSnapshot.serializer(),
            FileSystem.SYSTEM.read(filePath) { readUtf8() },
        )
    }.getOrNull()

    private fun writeSnapshot(snapshot: RuntimeHealthSnapshot) {
        runCatching {
            filePath.parent?.let(FileSystem.SYSTEM::createDirectories)
            val temporary = "$filePath.tmp".toPath()
            FileSystem.SYSTEM.write(temporary) {
                writeUtf8(json.encodeToString(RuntimeHealthSnapshot.serializer(), snapshot))
                writeUtf8("\n")
            }
            FileSystem.SYSTEM.atomicMove(temporary, filePath)
        }
    }

    private fun sanitizeCategory(value: String): String = value
        .substringAfterLast('.')
        .filter { it.isLetter() }
        .take(64)
        .ifBlank { "Unknown" }

    private fun nowIso(): String = Clock.System.now().toString().replace(" ", "T")
}

expect fun resolveRuntimeHealthPath(): String

internal expect fun installRuntimeCrashHook(recorder: RuntimeHealthRecorder)

internal expect class RuntimeHealthLock() {
    fun <T> withLock(block: () -> T): T
}
