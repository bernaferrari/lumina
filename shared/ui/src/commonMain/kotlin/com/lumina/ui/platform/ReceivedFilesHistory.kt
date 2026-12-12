package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import com.lumina.engine.files.LocalReceivedFiles
import com.lumina.engine.files.LocalReceivedFolders
import com.lumina.engine.files.ReceivedCatalogRecovery
import com.lumina.engine.files.ReceivedFileSource
import com.lumina.engine.files.ReceivedFolderSource
import com.lumina.engine.files.ReceivedLocalSource
import com.lumina.engine.protocol.FileTransferProgress
import com.lumina.engine.protocol.FileTransferState
import com.lumina.engine.protocol.TransferDirection
import com.lumina.engine.protocol.TransferItemKind
import com.lumina.engine.rust.FfiException
import com.lumina.ui.res.Res
import com.lumina.ui.res.common_folder
import com.lumina.ui.res.msg_file
import com.lumina.ui.res.pio_close_current_save_dialog
import com.lumina.ui.res.pio_couldn_t_remove_received_file
import com.lumina.ui.res.pio_couldn_t_save_this_file_try_again
import com.lumina.ui.res.pio_couldn_t_save_this_folder_try_again
import com.lumina.ui.res.pio_file_saved
import com.lumina.ui.res.pio_folder_access_removed_cleanup_unconfirmed
import com.lumina.ui.res.pio_folder_saved
import com.lumina.ui.res.pio_folder_saved_unconfirmed
import com.lumina.ui.res.pio_received_file_being_removed
import com.lumina.ui.res.pio_received_file_no_longer_available
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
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
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource

/** Display metadata only; [token] authorizes the native original descriptor, never a reconstructed path.
 * A blank [fileName] or [hostName] is unknown; the UI shows its own localized placeholder. */
data class ReceivedFileHistoryEntry(
    val token: String,
    val hostId: String,
    val hostName: String,
    val fileName: String,
    val size: Long,
    val itemKind: TransferItemKind = TransferItemKind.File,
    /** Display-only completion metadata until explicit Save can validate the exact local receipt. */
    val receiptUnavailable: Boolean = false,
)

/** Local downloads and Save jobs, independent of a network/session model. */
class ReceivedFilesHistory internal constructor(
    parentScope: CoroutineScope,
    private val open: suspend (String) -> Result<ReceivedFileSource>,
    private val forget: suspend (String) -> Result<Unit>,
    // Ownership transfers on invocation: the exporter closes this reader on every outcome/cancellation.
    private val export: suspend (ReceivedFileSource, () -> Boolean) -> Result<ReceivedFileExportOutcome>,
    val saveSupported: Boolean = true,
    private val openFolder: suspend (
        String,
    ) -> Result<ReceivedFolderSource> = { Result.failure(UnsupportedOperationException("Folder receipts are unavailable")) },
    private val forgetFolder: suspend (
        String,
    ) -> Result<Unit> = { Result.failure(UnsupportedOperationException("Folder receipts are unavailable")) },
    private val exportFolder: suspend (ReceivedFolderSource, () -> Boolean) -> Result<ReceivedFolderExportOutcome> = { source, _ ->
        source.close()
        Result.failure(UnsupportedOperationException("Folder Save is unavailable"))
    },
    val folderSaveSupported: Boolean = false,
    private val durableOrdinaryFiles: Boolean = false,
    catalogRecovery: StateFlow<ReceivedCatalogRecovery>? = null,
    private val recoverCatalog: suspend () -> Result<Unit> = { Result.success(Unit) },
    private val retryCatalog: suspend () -> Result<Unit> = { Result.success(Unit) },
    private val shutdownCatalog: suspend () -> Result<Unit> = { Result.success(Unit) },
) {
    private val owner = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + owner)

    // Shutdown cleanup must still run after the app parent is cancelled. It never owns a UI/OS picker.
    private val cleanupOwner = SupervisorJob()
    private val cleanupScope = CoroutineScope(parentScope.coroutineContext.minusKey(Job) + Dispatchers.Default + cleanupOwner)
    private val closeTask = MutableStateFlow<Job?>(null)
    private val lock = Mutex()
    private val admissionLock = Mutex()
    private class Admission(
        val token: String,
        val itemKind: TransferItemKind,
        var ownsReceipt: Boolean = false,
        var retired: Boolean = false,
    )
    private var admission: Admission? = null
    private val retiring = mutableSetOf<String>()
    private val tokenKinds = mutableMapOf<String, TransferItemKind>()
    private val catalogOwnedTokens = mutableSetOf<String>()
    private val shutdownTokens = mutableSetOf<String>()
    private val saves = mutableMapOf<String, Job>()
    private val _entries = MutableStateFlow<List<ReceivedFileHistoryEntry>>(emptyList())
    val entries: StateFlow<List<ReceivedFileHistoryEntry>> = _entries.asStateFlow()
    private val _exportingTokens = MutableStateFlow<Set<String>>(emptySet())
    val exportingTokens: StateFlow<Set<String>> = _exportingTokens.asStateFlow()
    private val _messages = MutableSharedFlow<UiText>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val messages: SharedFlow<UiText> = _messages.asSharedFlow()
    val recovery: StateFlow<ReceivedCatalogRecovery> = catalogRecovery ?: MutableStateFlow(ReceivedCatalogRecovery(loading = false))

    init {
        parentScope.coroutineContext[Job]?.invokeOnCompletion { close() }
        if (catalogRecovery != null) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                catalogRecovery.collect { recovered -> acceptRecoveredFiles(recovered) }
            }
            scope.launch { recoverCatalog() }
        }
    }

    fun recoverReceivedFiles(): Job = scope.launch { recoverCatalog() }
    fun retryFinishing(): Job = scope.launch { retryCatalog() }

    /** Native authenticated metadata is app-owned, independent of a current network callback.
     * Opening/hashing stays deferred to explicit Save; displayed IDs/names never open data. */
    private suspend fun acceptRecoveredFiles(recovered: ReceivedCatalogRecovery) = admissionLock.withLock {
        if (!durableOrdinaryFiles ||
            !owner.isActive ||
            recovered.loading ||
            recovered.error != null ||
            recovery.value !== recovered
        ) {
            return@withLock
        }
        val files = recovered.files
        // Ordinary rows must never be evicted/forgotten by shared history pressure.
        // Retire only existing ephemeral folders before exposing the native bounded snapshot.
        while (true) {
            val oldestFolder = lock.withLock {
                if (!owner.isActive || recovery.value !== recovered) return@withLock null
                val folders = _entries.value.filter { it.itemKind == TransferItemKind.Folder }
                val nativeTokens = files.mapTo(mutableSetOf()) { it.token }
                val awaitingCatalog = _entries.value.count {
                    it.itemKind == TransferItemKind.File && it.token !in catalogOwnedTokens && it.token !in nativeTokens
                }
                if (folders.size + files.size + awaitingCatalog <= MAX_RECEIVED_FILES) return@withLock null
                folders.firstOrNull { it.token !in retiring }?.also {
                    retiring.add(it.token)
                    saves[it.token]?.cancel()
                }
            } ?: break
            if (!retire(oldestFolder.token)) return@withLock
        }
        lock.withLock {
            // The collector may have waited behind a real descriptor admission. Never
            // let that captured older snapshot retire rows or cancel their current Save.
            if (!owner.isActive || recovery.value !== recovered) return@withLock
            val previous = _entries.value.associateBy { it.token }
            val folders = _entries.value.filter { it.itemKind == TransferItemKind.Folder }
            val nativeTokens = files.mapTo(mutableSetOf()) { it.token }
            // A current Completed callback can arrive before its catalog observation.
            // Absence in an older snapshot cannot revoke such an app-owned row.
            val awaitingCatalog = _entries.value.filter {
                it.itemKind == TransferItemKind.File && it.token !in catalogOwnedTokens && it.token !in nativeTokens
            }
            if (folders.size + files.size + awaitingCatalog.size > MAX_RECEIVED_FILES) return@withLock
            val lostTokens = _entries.value.filter {
                it.itemKind == TransferItemKind.File && it.token in catalogOwnedTokens && it.token !in nativeTokens
            }.map { it.token }
            lostTokens.forEach { token ->
                saves[token]?.cancel()
                tokenKinds.remove(token)
            }
            val ordinary = files.map { file ->
                tokenKinds[file.token] = TransferItemKind.File
                // Blank names stay blank; the row shows a localized placeholder ([displayFileName]).
                previous[file.token]?.copy(fileName = file.name, size = file.size) ?: ReceivedFileHistoryEntry(
                    file.token,
                    "",
                    "",
                    file.name,
                    file.size,
                )
            }
            catalogOwnedTokens.clear()
            catalogOwnedTokens.addAll(nativeTokens)
            _entries.value = ordinary + awaitingCatalog + folders
        }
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
            val token = when (transfer.itemKind) {
                TransferItemKind.File -> transfer.receivedFileToken?.takeIf { it.isNotBlank() && transfer.receivedFolderToken == null }
                TransferItemKind.Folder -> transfer.receivedFolderToken?.takeIf { it.isNotBlank() && transfer.receivedFileToken == null }
            } ?: continue
            if (transfer.state != FileTransferState.Completed || transfer.direction != TransferDirection.DOWNLOAD) continue
            val candidate = lock.withLock {
                if (!owner.isActive || !isCurrentOwner()) return@withLock null
                if (token in retiring) return@withLock null
                _entries.value.firstOrNull { it.token == token }?.let { entry ->
                    // An unavailable row owns its explicit retry. Repeated terminal
                    // snapshots neither reopen it nor claim successful admission.
                    if (durableOrdinaryFiles && entry.itemKind == TransferItemKind.File && transfer.itemKind == TransferItemKind.File) {
                        _entries.value = _entries.value.map {
                            if (it.token == token) it.copy(hostId = hostId, hostName = hostName.ifBlank { hostId }) else it
                        }
                    }
                    if (!entry.receiptUnavailable) attempted.add(token)
                    return@withLock null
                }
                Admission(token, transfer.itemKind).also { admission = it }
            } ?: continue
            var source: ReceivedLocalSource? = null
            try {
                val result = try {
                    openReceipt(token, candidate.itemKind)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    Result.failure(failure)
                }
                val opened = result.getOrNull()
                val metadata = if (opened == null) {
                    if (receiptAbsent(result.exceptionOrNull(), candidate.itemKind)) {
                        attempted.add(token)
                        continue
                    }
                    unavailableCompletion(hostId, hostName, transfer, token, candidate.itemKind)
                } else {
                    source = opened
                    // Local open validates the original FD. Only this admitted token may be retired.
                    withContext(NonCancellable) {
                        lock.withLock {
                            candidate.ownsReceipt = true
                            tokenKinds[token] = candidate.itemKind
                        }
                    }
                    try {
                        withContext(Dispatchers.IO) {
                            opened.validate()
                            check(opened.size >= 0)
                            ReceivedFileHistoryEntry(
                                token,
                                hostId,
                                hostName.ifBlank { hostId },
                                opened.name,
                                opened.size,
                                candidate.itemKind,
                            )
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        unavailableCompletion(hostId, hostName, transfer, token, candidate.itemKind)
                    }
                }
                val oldest = lock.withLock {
                    if (!owner.isActive || !isCurrentOwner() || candidate.retired || token in retiring) return@withLock null
                    _entries.value.takeIf { it.size >= MAX_RECEIVED_FILES }?.firstOrNull {
                        !durableOrdinaryFiles || it.itemKind == TransferItemKind.Folder
                    }?.also {
                        retiring.add(it.token)
                        saves[it.token]?.cancel()
                    }
                }
                if (oldest != null && !retire(oldest.token)) continue
                lock.withLock {
                    if (!owner.isActive || !isCurrentOwner() || candidate.retired || token in retiring) return@withLock
                    if (_entries.value.none { it.token == token } && _entries.value.size < MAX_RECEIVED_FILES) {
                        // This authenticated Completed callback's opaque receipt is
                        // now app-owned for retry/Forget, not a new path authority.
                        candidate.ownsReceipt = true
                        tokenKinds[token] = candidate.itemKind
                        _entries.value = _entries.value + metadata
                        if (!metadata.receiptUnavailable) attempted.add(token)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed retirement/admission cannot finalize observation of this token.
            } finally {
                withContext(NonCancellable) {
                    source?.let { withContext(Dispatchers.IO) { runCatching { it.close() } } }
                    lock.withLock {
                        if (!owner.isActive && candidate.ownsReceipt) {
                            shutdownTokens.add(token)
                        } else if (_entries.value.none { it.token == token } && token !in retiring) {
                            tokenKinds.remove(token)
                        }
                        if (admission === candidate) admission = null
                    }
                }
            }
        }
        attempted
    }

    /** Authenticated callback metadata is only a retry label; Save still opens the native token. */
    private fun unavailableCompletion(
        hostId: String,
        hostName: String,
        transfer: FileTransferProgress,
        token: String,
        kind: TransferItemKind,
    ) = ReceivedFileHistoryEntry(
        token,
        hostId,
        hostName.ifBlank { hostId },
        transfer.fileName,
        transfer.totalBytes.coerceAtLeast(0),
        kind,
        receiptUnavailable = true,
    )

    fun canSave(entry: ReceivedFileHistoryEntry): Boolean = when (entry.itemKind) {
        TransferItemKind.File -> saveSupported
        TransferItemKind.Folder -> folderSaveSupported
    }

    private suspend fun openReceipt(token: String, kind: TransferItemKind): Result<ReceivedLocalSource> = when (kind) {
        TransferItemKind.File -> open(token)
        TransferItemKind.Folder -> openFolder(token)
    }

    /** Save's reader transfers exactly once to the existing snapshot exporter. */
    fun save(token: String): Job = scope.launch {
        val job = currentCoroutineContext()[Job]!!
        val admitted = lock.withLock {
            when {
                !owner.isActive || _entries.value.firstOrNull { it.token == token }?.let(::canSave) == false -> false
                _entries.value.none { it.token == token } -> {
                    _messages.tryEmit(uiText(Res.string.pio_received_file_no_longer_available))
                    false
                }
                token in retiring -> {
                    _messages.tryEmit(uiText(Res.string.pio_received_file_being_removed))
                    false
                }
                token in saves -> false
                saves.size >= MAX_SAVE_JOBS -> {
                    _messages.tryEmit(uiText(Res.string.pio_close_current_save_dialog))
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
        var untransferred: ReceivedLocalSource? = null
        try {
            val kind = lock.withLock { tokenKinds[token] } ?: return@launch
            val result = openReceipt(token, kind)
            val opened = result.getOrNull()
            if (opened == null) {
                if (owner.isActive && job.isActive) {
                    val absent = receiptAbsent(result.exceptionOrNull(), kind)
                    if (absent) {
                        remove(token)
                    } else {
                        lock.withLock {
                            if (owner.isActive && job.isActive && token !in retiring) {
                                _entries.value = _entries.value.map { if (it.token == token) it.copy(receiptUnavailable = true) else it }
                            }
                        }
                    }
                    if (owner.isActive && job.isActive) {
                        _messages.tryEmit(
                            if (absent) {
                                uiText(Res.string.pio_received_file_no_longer_available)
                            } else {
                                uiText(Res.string.pio_couldn_t_save_this_file_try_again)
                            },
                        )
                    }
                }
                return@launch
            }
            untransferred = opened
            if (!owner.isActive || !job.isActive || _entries.value.none { it.token == token }) return@launch
            if (_entries.value.firstOrNull { it.token == token }?.receiptUnavailable == true) {
                val verified = withContext(Dispatchers.IO) {
                    opened.validate()
                    check(opened.size >= 0)
                    opened.name to opened.size
                }
                val promoted = lock.withLock {
                    if (!owner.isActive ||
                        !job.isActive ||
                        token in retiring ||
                        _entries.value.none { it.token == token }
                    ) {
                        return@withLock false
                    }
                    _entries.value = _entries.value.map {
                        if (it.token ==
                            token
                        ) {
                            it.copy(fileName = verified.first, size = verified.second, receiptUnavailable = false)
                        } else {
                            it
                        }
                    }
                    true
                }
                if (!promoted) return@launch
            }
            untransferred = null
            val available = { owner.isActive && job.isActive && _entries.value.any { it.token == token } }
            when (opened) {
                is ReceivedFolderSource -> {
                    val outcome = exportFolder(opened, available)
                    // An actual atomic publication remains saved if Cancel arrived immediately afterward.
                    if (owner.isActive && _entries.value.any { it.token == token }) {
                        outcome.fold(
                            onSuccess = {
                                when (it) {
                                    ReceivedFolderExportOutcome.Saved -> _messages.tryEmit(uiText(Res.string.pio_folder_saved))
                                    ReceivedFolderExportOutcome.PublishedUnconfirmed -> _messages.tryEmit(
                                        uiText(Res.string.pio_folder_saved_unconfirmed),
                                    )
                                    ReceivedFolderExportOutcome.Cancelled -> Unit
                                }
                            },
                            onFailure = {
                                if (job.isActive) {
                                    _messages.tryEmit(
                                        (it as? ReceivedFileExportFailure)?.text
                                            ?: it.message?.let(::verbatim)
                                            ?: uiText(Res.string.pio_couldn_t_save_this_folder_try_again),
                                    )
                                }
                            },
                        )
                    }
                }
                is ReceivedFileSource -> {
                    val outcome = export(opened, available)
                    if (!owner.isActive || !job.isActive || _entries.value.none { it.token == token }) return@launch
                    outcome.fold(
                        onSuccess = { if (it == ReceivedFileExportOutcome.Saved) _messages.tryEmit(uiText(Res.string.pio_file_saved)) },
                        onFailure = {
                            _messages.tryEmit(
                                (it as? ReceivedFileExportFailure)?.text ?: uiText(Res.string.pio_couldn_t_save_this_file_try_again),
                            )
                        },
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (owner.isActive && job.isActive) _messages.tryEmit(uiText(Res.string.pio_couldn_t_save_this_file_try_again))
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
            val pending = admission?.takeIf { it.token == token && it.ownsReceipt }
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
                    when (lock.withLock { tokenKinds[token] } ?: TransferItemKind.File) {
                        TransferItemKind.File -> forget(token)
                        TransferItemKind.Folder -> forgetFolder(token)
                    }
                } catch (failure: Exception) {
                    Result.failure(failure)
                }
                val kind = lock.withLock { tokenKinds[token] } ?: TransferItemKind.File
                val cleanupUnconfirmed = kind == TransferItemKind.Folder && folderCleanupUnconfirmed(result.exceptionOrNull())
                if (result.isSuccess || receiptAbsent(result.exceptionOrNull(), kind) || cleanupUnconfirmed) {
                    lock.withLock {
                        _entries.value = _entries.value.filterNot { it.token == token }
                        shutdownTokens.remove(token)
                        tokenKinds.remove(token)
                        catalogOwnedTokens.remove(token)
                    }
                    if (durableOrdinaryFiles && owner.isActive) {
                        // Forget is already confirmed. A best-effort worker wake cannot undo it.
                        try {
                            retryCatalog()
                        } catch (_: Exception) {
                            // Recovery exposes its own retry state; this receipt stays removed.
                        }
                    }
                    if (cleanupUnconfirmed &&
                        owner.isActive
                    ) {
                        _messages.tryEmit(uiText(Res.string.pio_folder_access_removed_cleanup_unconfirmed))
                    }
                    return@withContext true
                }
                if (attempt < 2) delay(50L shl attempt)
            }
            if (owner.isActive) _messages.tryEmit(uiText(Res.string.pio_couldn_t_remove_received_file))
            false
        } finally {
            lock.withLock { retiring.remove(token) }
        }
    }

    /** Nonblocking request; joins owned Save/admission jobs, then retires ephemeral receipts
     * and joins the durable native owner without treating process shutdown as user Forget. */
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
            val tokens = lock.withLock {
                shutdownTokens.filter { token -> !durableOrdinaryFiles || tokenKinds[token] == TransferItemKind.Folder }
            }
            var retired = true
            tokens.forEach { if (!retire(it)) retired = false }
            // IO lifetime cleanup only; no history memory/admission lock is held here.
            val shutdown = withContext(NonCancellable) { shutdownCatalog() }
            lock.withLock {
                shutdownTokens.clear()
                tokenKinds.clear()
                catalogOwnedTokens.clear()
            }
            shutdown.getOrThrow()
            check(retired) { "Couldn’t retire an owned received-file token" }
        }
        if (closeTask.compareAndSet(null, cleanup)) {
            cleanup.invokeOnCompletion { cleanupOwner.cancel() }
            cleanup.start()
            return cleanup
        }
        cleanup.cancel()
        return closeTask.value!!
    }

    private fun receiptAbsent(failure: Throwable?, kind: TransferItemKind): Boolean {
        val code = (failure as? FfiException)?.code ?: return false
        // Local open/forget expose absence as an exact native case/domain.
        // A generated Swift error type domain does not identify its enum case.
        return code == "FileTransfer" || (kind == TransferItemKind.Folder && code == "LuminaReceivedFolderAbsent")
    }

    private fun folderCleanupUnconfirmed(failure: Throwable?): Boolean =
        (failure as? FfiException)?.code.let { it == "InvalidInput" || it == "LuminaReceivedFolderCleanup" }

    private companion object {
        const val MAX_RECEIVED_FILES = 64
        const val MAX_SAVE_JOBS = 2
    }
}

/** The row's name; an unknown (blank) receipt name shows the localized "File" / "Folder" placeholder. */
@Composable
fun ReceivedFileHistoryEntry.displayFileName(): String = if (fileName.isNotBlank()) {
    fileName
} else {
    stringResource(if (itemKind == TransferItemKind.Folder) Res.string.common_folder else Res.string.msg_file)
}

internal fun createReceivedFilesHistory(scope: CoroutineScope): ReceivedFilesHistory = ReceivedFilesHistory(
    scope,
    LocalReceivedFiles::open,
    LocalReceivedFiles::forget,
    { source, available -> exportReceivedFileSnapshot(source, available) },
    saveSupported = canExportReceivedFile(),
    openFolder = LocalReceivedFolders::open,
    forgetFolder = LocalReceivedFolders::forget,
    exportFolder = { source, available -> exportReceivedFolder(source, available) },
    folderSaveSupported = canExportReceivedFolder(),
    durableOrdinaryFiles = LocalReceivedFiles.durableRecoverySupported,
    catalogRecovery = LocalReceivedFiles.recovery,
    recoverCatalog = LocalReceivedFiles::recover,
    retryCatalog = LocalReceivedFiles::retryFinishing,
    shutdownCatalog = LocalReceivedFiles::shutdown,
)
