package com.lumina.ui.platform

import com.lumina.engine.files.LocalReceivedFiles
import com.lumina.engine.files.ReceivedFileSource
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.TransferDirection
import com.lumina.engine.rust.FfiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Display metadata only; [token] authorizes the native original descriptor, never a reconstructed path. */
data class ReceivedFileHistoryEntry(val token: String, val hostId: String, val hostName: String, val fileName: String, val size: Long)

/** Same-process local downloads and Save jobs, independent of a network/session model. */
class ReceivedFilesHistory internal constructor(
    parentScope: CoroutineScope,
    private val open: suspend (String) -> Result<ReceivedFileSource>,
    private val forget: suspend (String) -> Result<Unit>,
    // Ownership transfers on invocation: the exporter closes this reader on every outcome/cancellation.
    private val export: suspend (ReceivedFileSource, () -> Boolean) -> Result<ReceivedFileExportOutcome>,
    val saveSupported: Boolean = true,
) {
    private val owner = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + owner)

    // Shutdown cleanup must still run after the app parent is cancelled. It never owns a UI/OS picker.
    private val cleanupOwner = SupervisorJob()
    private val cleanupScope = CoroutineScope(parentScope.coroutineContext.minusKey(Job) + Dispatchers.Default + cleanupOwner)
    private val closeTask = MutableStateFlow<Job?>(null)
    private val lock = Mutex()
    private val admissionLock = Mutex()
    private class Admission(val token: String, var validated: Boolean = false, var retired: Boolean = false)
    private var admission: Admission? = null
    private val retiring = mutableSetOf<String>()
    private val shutdownTokens = mutableSetOf<String>()
    private val saves = mutableMapOf<String, Job>()
    private val _entries = MutableStateFlow<List<ReceivedFileHistoryEntry>>(emptyList())
    val entries: StateFlow<List<ReceivedFileHistoryEntry>> = _entries.asStateFlow()
    private val _exportingTokens = MutableStateFlow<Set<String>>(emptySet())
    val exportingTokens: StateFlow<Set<String>> = _exportingTokens.asStateFlow()
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    init {
        parentScope.coroutineContext[Job]?.invokeOnCompletion { close() }
    }

    /** Current receiving owner only, before its terminal transfer history is coalesced to sixteen rows. */
    internal suspend fun recordCompleted(
        hostId: String,
        hostName: String,
        transfers: List<FileTransferProgress>,
        isCurrentOwner: () -> Boolean,
    ): Set<String> = admissionLock.withLock {
        val attempted = mutableSetOf<String>()
        for (transfer in transfers) {
            if (!owner.isActive || !isCurrentOwner()) break
            val token = transfer.receivedFileToken?.takeIf(String::isNotBlank) ?: continue
            if (transfer.state != FileTransferState.Completed || transfer.direction != TransferDirection.DOWNLOAD) continue
            val candidate = lock.withLock {
                if (!owner.isActive || !isCurrentOwner()) return@withLock null
                if (token in retiring || _entries.value.any { it.token == token }) {
                    attempted.add(token)
                    return@withLock null
                }
                Admission(token).also { admission = it }
            } ?: continue
            var source: ReceivedFileSource? = null
            try {
                val opened = open(token).getOrNull()
                if (opened == null) {
                    attempted.add(token)
                    continue
                }
                source = opened
                // LocalReceivedFiles.open validates the original FD; only this admitted token may be retired.
                withContext(NonCancellable) { lock.withLock { candidate.validated = true } }
                val metadata = withContext(Dispatchers.IO) {
                    opened.validate()
                    check(opened.size >= 0)
                    ReceivedFileHistoryEntry(token, hostId, hostName.ifBlank { hostId }, opened.name.ifBlank { "File" }, opened.size)
                }
                val oldest = lock.withLock {
                    if (!owner.isActive || !isCurrentOwner() || candidate.retired || token in retiring) return@withLock null
                    _entries.value.takeIf { it.size >= MAX_RECEIVED_FILES }?.first()?.also {
                        retiring.add(it.token)
                        saves[it.token]?.cancel()
                    }
                }
                if (oldest != null && !retire(oldest.token)) continue
                lock.withLock {
                    if (!owner.isActive || !isCurrentOwner() || candidate.retired || token in retiring) return@withLock
                    if (_entries.value.none { it.token == token } && _entries.value.size < MAX_RECEIVED_FILES) {
                        _entries.value = _entries.value + metadata
                        attempted.add(token)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                attempted.add(token)
            } finally {
                withContext(NonCancellable) {
                    source?.let { withContext(Dispatchers.IO) { runCatching { it.close() } } }
                    lock.withLock {
                        if (!owner.isActive && candidate.validated) shutdownTokens.add(token)
                        if (admission === candidate) admission = null
                    }
                }
            }
        }
        attempted
    }

    /** Save's reader transfers exactly once to the existing snapshot exporter. */
    fun save(token: String): Job = scope.launch {
        val job = currentCoroutineContext()[Job]!!
        val admitted = lock.withLock {
            when {
                !owner.isActive || !saveSupported -> false
                _entries.value.none { it.token == token } -> {
                    _messages.tryEmit("Received file is no longer available. Download it again.")
                    false
                }
                token in retiring -> {
                    _messages.tryEmit("This received file is being removed. Try again.")
                    false
                }
                token in saves -> false
                saves.size >= MAX_SAVE_JOBS -> {
                    _messages.tryEmit("Close the current Save dialog and try again.")
                    false
                }
                else -> {
                    saves[token] = job
                    _exportingTokens.value = saves.keys.toSet()
                    true
                }
            }
        }
        if (!admitted) return@launch
        var untransferred: ReceivedFileSource? = null
        try {
            val result = open(token)
            val opened = result.getOrNull()
            if (opened == null) {
                if (owner.isActive && job.isActive) {
                    val absent = receiptAbsent(result.exceptionOrNull())
                    if (absent) remove(token)
                    if (owner.isActive && job.isActive) {
                        _messages.tryEmit(
                            if (absent) {
                                "Received file is no longer available. Download it again."
                            } else {
                                "Couldn't save this file. Try again."
                            },
                        )
                    }
                }
                return@launch
            }
            untransferred = opened
            if (!owner.isActive || !job.isActive || _entries.value.none { it.token == token }) return@launch
            untransferred = null
            val outcome = export(opened) { owner.isActive && job.isActive && _entries.value.any { it.token == token } }
            if (!owner.isActive || !job.isActive || _entries.value.none { it.token == token }) return@launch
            outcome.fold(
                onSuccess = { if (it == ReceivedFileExportOutcome.Saved) _messages.tryEmit("File saved.") },
                onFailure = { _messages.tryEmit((it as? ReceivedFileExportFailure)?.message ?: "Couldn't save this file. Try again.") },
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (owner.isActive && job.isActive) _messages.tryEmit("Couldn't save this file. Try again.")
        } finally {
            withContext(NonCancellable) {
                untransferred?.let { withContext(Dispatchers.IO) { runCatching { it.close() } } }
                lock.withLock {
                    if (saves[token] === job) saves.remove(token)
                    _exportingTokens.value = if (owner.isActive) saves.keys.toSet() else emptySet()
                }
            }
        }
    }

    fun cancelSave(token: String): Job = scope.launch { lock.withLock { saves[token] }?.cancel() }
    fun dismiss(token: String): Job = scope.launch { remove(token) }

    private suspend fun remove(token: String) {
        val caller = currentCoroutineContext()[Job]
        val admitted = lock.withLock {
            val pending = admission?.takeIf { it.token == token && it.validated }
            if ((_entries.value.none { it.token == token } && pending == null) || token in retiring) return@withLock false
            pending?.retired = true
            retiring.add(token)
            saves[token]?.takeUnless { it === caller }?.cancel()
            true
        }
        if (admitted) retire(token)
    }

    /** Unknown native token is already retired. Other local failures keep the row for an explicit retry. */
    private suspend fun retire(token: String): Boolean = withContext(NonCancellable) {
        try {
            repeat(3) { attempt ->
                val result = try {
                    forget(token)
                } catch (failure: Exception) {
                    Result.failure(failure)
                }
                if (result.isSuccess || receiptAbsent(result.exceptionOrNull())) {
                    lock.withLock {
                        _entries.value = _entries.value.filterNot { it.token == token }
                        shutdownTokens.remove(token)
                    }
                    return@withContext true
                }
                if (attempt < 2) delay(50L shl attempt)
            }
            if (owner.isActive) _messages.tryEmit("Couldn't remove this received file. Try again.")
            false
        } finally {
            lock.withLock { retiring.remove(token) }
        }
    }

    /** Nonblocking request; returned Job drains owned readers/snapshots and revokes known tokens even after parent cancellation. */
    fun close(): Job {
        owner.cancel()
        closeTask.value?.let { return it }
        val cleanup = cleanupScope.launch(start = CoroutineStart.LAZY) {
            lock.withLock {
                admission?.retired = true
                shutdownTokens.addAll(_entries.value.map { it.token })
                _entries.value = emptyList()
                _exportingTokens.value = emptySet()
            }
            owner.join()
            admissionLock.withLock { /* Admission's finally closes any acquired descriptor. */ }
            val tokens = lock.withLock { shutdownTokens.toList() }
            var retired = true
            tokens.forEach { if (!retire(it)) retired = false }
            check(retired) { "Couldn't retire an owned received-file token" }
        }
        if (closeTask.compareAndSet(null, cleanup)) {
            cleanup.invokeOnCompletion { cleanupOwner.cancel() }
            cleanup.start()
            return cleanup
        }
        cleanup.cancel()
        return closeTask.value!!
    }

    private fun receiptAbsent(failure: Throwable?): Boolean {
        val code = (failure as? FfiException)?.code ?: return false
        // This native function returns only FileTransfer for unknown/already-forgotten tokens.
        // Swift bridges that generated error enum as NSError's type domain rather than its case.
        return code == "FileTransfer" || code.substringAfterLast('.') == "LuminaFfiError"
    }

    private companion object {
        const val MAX_RECEIVED_FILES = 64
        const val MAX_SAVE_JOBS = 2
    }
}

internal fun createReceivedFilesHistory(scope: CoroutineScope): ReceivedFilesHistory = ReceivedFilesHistory(
    scope,
    LocalReceivedFiles::open,
    LocalReceivedFiles::forget,
    { source, available -> exportReceivedFileSnapshot(source, available) },
    saveSupported = canExportReceivedFile(),
)
