package com.lumina.ui.platform

import android.app.Activity
import android.content.ClipData
import android.content.ContentResolver
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.webkit.MimeTypeMap
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.repository.ConfigRepository
import com.lumina.ui.components.OmarchyAlertDialog
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.Res
import com.lumina.ui.res.done
import com.lumina.ui.res.pio_checking_this_save
import com.lumina.ui.res.pio_couldn_t_check_this_save
import com.lumina.ui.res.pio_couldn_t_finish_save
import com.lumina.ui.res.pio_couldn_t_open_share
import com.lumina.ui.res.pio_couldn_t_prepare_save_check_storage
import com.lumina.ui.res.pio_if_you_chose_a_location
import com.lumina.ui.res.pio_received_file
import com.lumina.ui.res.pio_share_file
import com.lumina.ui.res.platform_check_this_save
import com.lumina.ui.res.platform_couldn_t_dismiss_this_notice_try
import com.lumina.ui.res.platform_later
import com.lumina.ui.res.platform_retry
import com.lumina.ui.res.settings_load_failed
import com.lumina.ui.security.AppLockGate
import com.lumina.ui.security.loadedConfiguration
import com.lumina.ui.text.uiText
import com.lumina.ui.theme.LuminaTheme
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume

internal const val RECEIVED_EXPORT_REQUEST = "com.lumina.receivedExportRequest"

internal enum class AndroidReceivedExportPhase { Choices, DestinationPicker, Copying, Sharing }

/** The non-exported Activity receives only an opaque request, never a source path or URI. */
internal class AndroidReceivedExportRequest(
    val file: ReceivedFileExportLease,
    private val continuation: CancellableContinuation<Result<ReceivedFileExportOutcome>>,
) {
    val token: String = UUID.randomUUID().toString()
    var activity: ReceivedFileExportActivity? = null
    var copyJob: Job? = null
    var phase by mutableStateOf(AndroidReceivedExportPhase.Choices)
    val copyOwner = ReceivedDocumentSaveOwner()
    var cancelling by mutableStateOf(false)
    var done = false
        private set
    fun complete(result: Result<ReceivedFileExportOutcome>) {
        if (done) return
        done = true
        CoroutineScope(Dispatchers.Main).launch {
            // This finisher is outside the owned writer; no result retires its source early.
            copyOwner.joinAndRetire()
            copyJob?.join()
            finishReceivedExportReading(file)
            if (ReceivedFileExportActivity.requests[token] === this@AndroidReceivedExportRequest) {
                ReceivedFileExportActivity.requests.remove(token)
            }
            activity?.finish()
            if (continuation.isActive) continuation.resume(result)
        }
    }
    fun cancel() {
        CoroutineScope(Dispatchers.Main).launch {
            copyOwner.cancelAndJoin()
            copyJob?.cancelAndJoin()
            complete(Result.success(ReceivedFileExportOutcome.Cancelled))
        }
    }
}

class ReceivedFileExportActivity : FragmentActivity() {
    internal companion object {
        val requests = mutableMapOf<String, AndroidReceivedExportRequest>()
    }
    private var request: AndroidReceivedExportRequest? = null
    private var requestToken: String? = null
    private var recovering = false
    private var recoveredNotice by mutableStateOf<ReceivedSaveIntentNotice?>(null)
    private var recoveryBusy by mutableStateOf(false)
    private var recoveryLoaded by mutableStateOf(false)
    private var recoveryFailed by mutableStateOf(false)
    private val journal by lazy { AndroidReceivedSaveJournal.get(applicationContext) }
    private val save = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val destination = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
        val pending = request
        if (pending == null) {
            // A new process has no original reader/writer authority. Only record its
            // actual restored OS result as a notice; never revive the old copy.
            recordRestoredSaveResult(destination != null)
            return@registerForActivityResult
        }
        if (pending.done) return@registerForActivityResult
        // Duplicate/restored results cannot start a second owned writer.
        if (pending.phase != AndroidReceivedExportPhase.DestinationPicker) return@registerForActivityResult
        if (destination == null) {
            pending.phase = AndroidReceivedExportPhase.Copying
            pending.copyJob = lifecycleScope.launch {
                try {
                    journal.cancelUnselected(pending.token)
                    pending.complete(Result.success(ReceivedFileExportOutcome.Cancelled))
                } catch (cancelled: CancellationException) {
                    pending.complete(Result.success(ReceivedFileExportOutcome.Cancelled))
                    throw cancelled
                } catch (failure: Exception) {
                    pending.complete(
                        Result.failure(
                            ReceivedFileExportFailure(uiText(Res.string.pio_couldn_t_finish_save), failure),
                        ),
                    )
                }
            }
        } else {
            pending.phase = AndroidReceivedExportPhase.Copying
            val saveJournal = journal
            val copy = ReceivedDocumentSaveCopy {
                // Only the actual exact-copy/successful-close path retires this notice.
                withContext(NonCancellable) { saveJournal.acknowledge(pending.token) }
            }
            val resolver = applicationContext.contentResolver
            pending.copyOwner.launch {
                try {
                    check(saveJournal.markDestinationChosen(pending.token)) { "Save request is unavailable." }
                    copyAndroidReceivedDocument(resolver, copy, pending.file, destination) { copied ->
                        withContext(Dispatchers.Main) { pending.copyOwner.recordProgress(copied, pending.file.size) }
                    }
                    pending.complete(Result.success(ReceivedFileExportOutcome.Saved))
                } catch (cancelled: CancellationException) {
                    withContext(NonCancellable) { pending.complete(copy.interruptionOutcome(cancelled)) }
                    throw cancelled
                } catch (failure: Exception) {
                    withContext(NonCancellable) { pending.complete(copy.interruptionOutcome(failure)) }
                }
            }
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val token = intent.getStringExtra(RECEIVED_EXPORT_REQUEST)
        requestToken = token
        val pending = requests[token]
        if (pending == null) {
            showRestoredSaveNotice()
            return
        }
        if (pending.done) {
            finish()
            return
        }
        request = pending
        pending.activity = this
        setProtectedContent {
            when (pending.phase) {
                AndroidReceivedExportPhase.Choices -> ReceivedFileActionsDialog(
                    name = pending.file.path.name,
                    onSave = { launchSave(pending) },
                    onShare = { if (!pending.done) share(pending) },
                    onCancel = { pending.complete(Result.success(ReceivedFileExportOutcome.Cancelled)) },
                )
                AndroidReceivedExportPhase.Copying -> ReceivedFileSaveDialog(
                    pending.file.path.name,
                    pending.copyOwner.progress.collectAsState().value,
                    pending.cancelling,
                ) {
                    if (!pending.cancelling) {
                        pending.cancelling = true
                        pending.cancel()
                    }
                }
                // The OS restores its own document/share picker; do not launch duplicates.
                AndroidReceivedExportPhase.DestinationPicker, AndroidReceivedExportPhase.Sharing -> Unit
            }
        }
    }

    private fun setProtectedContent(content: @Composable () -> Unit) = setContent {
        val repository = koinInject<ConfigRepository>()
        val configurations = remember(repository) {
            repository.loadedConfiguration().map { Result.success(it) }.catch { emit(Result.failure(it)) }
        }
        val config by configurations.collectAsState(initial = null)
        LuminaTheme {
            config?.fold(
                onSuccess = { AppLockGate(config = it, content = content) },
                onFailure = {
                    OmarchyAlertDialog(
                        onDismissRequest = { finish() },
                        title = { Text(stringResource(Res.string.platform_check_this_save)) },
                        text = { Text(stringResource(Res.string.settings_load_failed)) },
                        confirmButton = { OmarchyTextButton(onClick = { finish() }) { Text(stringResource(Res.string.done)) } },
                    )
                },
            )
        }
    }
    private fun launchSave(pending: AndroidReceivedExportRequest) {
        if (pending.done || pending.phase != AndroidReceivedExportPhase.Choices) return
        pending.phase = AndroidReceivedExportPhase.DestinationPicker
        pending.copyJob = lifecycleScope.launch {
            try {
                // Durable intent precedes the picker and does not include source authority.
                journal.begin(pending.token, pending.file.path.name)
                currentCoroutineContext().ensureActive()
                if (pending.done) return@launch
                save.launch(
                    Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = mimeType(pending.file.path.name)
                        putExtra(Intent.EXTRA_TITLE, pending.file.path.name)
                    },
                )
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) { suspendRunCatching { journal.cancelUnselected(pending.token) } }
                pending.complete(Result.success(ReceivedFileExportOutcome.Cancelled))
                throw cancelled
            } catch (failure: Exception) {
                withContext(NonCancellable) { suspendRunCatching { journal.cancelUnselected(pending.token) } }
                pending.complete(
                    Result.failure(
                        if (failure is ReceivedFileExportFailure) {
                            failure
                        } else {
                            ReceivedFileExportFailure(uiText(Res.string.pio_couldn_t_prepare_save_check_storage), failure)
                        },
                    ),
                )
            }
        }
    }

    private fun showRestoredSaveNotice() {
        if (requestToken == null) {
            finish()
            return
        }
        recovering = true
        AndroidReceivedSaveRecoverySession.restoredActivityVisible = true
        setProtectedContent {
            val notice = recoveredNotice
            if (notice != null) {
                InterruptedReceivedSaveNoticeDialog(
                    notice.name,
                    notice.destinationChosen,
                    recoveryBusy,
                    onLater = {
                        AndroidReceivedSaveRecoverySession.deferred += notice.id
                        finish()
                    },
                    onDismissNotice = {
                        if (!recoveryBusy) {
                            lifecycleScope.launch {
                                recoveryBusy = true
                                try {
                                    journal.acknowledge(notice.id)
                                    finish()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    recoveryFailed = true
                                } finally {
                                    recoveryBusy = false
                                }
                            }
                        }
                    },
                    failureMessage = if (recoveryFailed) stringResource(Res.string.platform_couldn_t_dismiss_this_notice_try) else null,
                )
            } else if (recoveryFailed) {
                OmarchyAlertDialog(
                    onDismissRequest = { finish() },
                    title = { Text(stringResource(Res.string.platform_check_this_save)) },
                    text = { Text(stringResource(Res.string.pio_couldn_t_check_this_save)) },
                    dismissButton = { OmarchyTextButton(onClick = { finish() }) { Text(stringResource(Res.string.platform_later)) } },
                    confirmButton = {
                        OmarchyTextButton(onClick = { lifecycleScope.launch { reloadRestoredNotice() } }) {
                            Text(stringResource(Res.string.platform_retry))
                        }
                    },
                )
            } else {
                // Do not finish on an absent notice before Android delivers its
                // registered restored result. The user may close this inspection.
                OmarchyAlertDialog(
                    onDismissRequest = { finish() },
                    title = { Text(stringResource(Res.string.platform_check_this_save)) },
                    text = {
                        Text(
                            if (recoveryLoaded) {
                                stringResource(Res.string.pio_if_you_chose_a_location)
                            } else {
                                stringResource(Res.string.pio_checking_this_save)
                            },
                        )
                    },
                    confirmButton = { OmarchyTextButton(onClick = { finish() }) { Text(stringResource(Res.string.done)) } },
                )
            }
            // Registered restored picker results load through the same journal owner.
            // A new Activity never launches another picker or a document writer.
        }
        lifecycleScope.launch { reloadRestoredNotice() }
    }

    private suspend fun reloadRestoredNotice() {
        try {
            recoveredNotice = journal.notices().firstOrNull { it.id == requestToken }
            recoveryFailed = false
            recoveryLoaded = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            recoveryFailed = true
        }
    }

    private fun recordRestoredSaveResult(destinationReturned: Boolean) {
        val token = requestToken ?: return
        lifecycleScope.launch {
            try {
                if (destinationReturned) {
                    // A dismissed/missing notice may precede a late genuine OS result.
                    // The non-exported restored Activity's opaque ID only creates a
                    // generic notice; it cannot mint any source/token/write authority.
                    if (journal.notices().none { it.id == token }) journal.begin(token, "Received file")
                    journal.markDestinationChosen(token)
                } else {
                    journal.cancelUnselected(token)
                }
                reloadRestoredNotice()
                if (!destinationReturned && recoveredNotice == null) finish()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                recoveryFailed = true
            }
        }
    }
    override fun onDestroy() {
        if (recovering) AndroidReceivedSaveRecoverySession.restoredActivityVisible = false
        val pending = request
        if (pending?.activity === this) pending.activity = null
        if (isFinishing) pending?.cancel()
        super.onDestroy()
    }
    private fun share(pending: AndroidReceivedExportRequest) {
        if (pending.done || pending.phase != AndroidReceivedExportPhase.Choices) return
        pending.phase = AndroidReceivedExportPhase.Sharing
        pending.copyJob = lifecycleScope.launch {
            try {
                validateReceivedExport(pending.file)
                currentCoroutineContext().ensureActive()
                if (pending.done) return@launch
                val uri = FileProvider.getUriForFile(
                    this@ReceivedFileExportActivity,
                    packageName + ".ReceivedFileProvider",
                    File(pending.file.path.toString()),
                )
                val clipLabel = org.jetbrains.compose.resources.getString(Res.string.pio_received_file)
                val chooserTitle = org.jetbrains.compose.resources.getString(Res.string.pio_share_file)
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = mimeType(pending.file.path.name)
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri(clipLabel, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(share, chooserTitle))
                // The receiving app may read immediately. Persist the handoff even if this
                // Activity is recreated before its lifecycle coroutine resumes.
                withContext(NonCancellable) {
                    markReceivedExportHandedOff(pending.file)
                    // The chooser does not report whether an external app consumed the stream.
                    pending.complete(Result.success(ReceivedFileExportOutcome.HandedOff))
                }
            } catch (cancelled: CancellationException) {
                pending.complete(Result.success(ReceivedFileExportOutcome.Cancelled))
                throw cancelled
            } catch (failure: Exception) {
                pending.complete(Result.failure(ReceivedFileExportFailure(uiText(Res.string.pio_couldn_t_open_share), failure)))
            }
        }
    }
    private fun mimeType(name: String): String = MimeTypeMap.getSingleton()
        .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase(Locale.ROOT)) ?: "application/octet-stream"
}

/** Direct adapters preserve the original Java stream calls, without added buffering. */
private class AndroidReceivedDocumentInput(private val stream: InputStream) : ReceivedDocumentInput {
    override fun read(buffer: ByteArray): Int = stream.read(buffer)
    override fun close() = stream.close()
}

private class AndroidReceivedDocumentOutput(private val stream: OutputStream) : ReceivedDocumentOutput {
    override fun write(buffer: ByteArray, offset: Int, count: Int) = stream.write(buffer, offset, count)
    override fun flush() = stream.flush()
    override fun close() = stream.close()
}

private suspend fun copyAndroidReceivedDocument(
    resolver: ContentResolver,
    copy: ReceivedDocumentSaveCopy,
    file: ReceivedFileExportLease,
    destination: Uri,
    onProgress: suspend (Long) -> Unit,
) = withContext(Dispatchers.IO) {
    validateReceivedExport(file)
    // An OS-selected document is the only destination; no broad storage grant.
    val descriptor = Os.open(file.path.toString(), OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
    val input = FileInputStream(descriptor)
    val output = try {
        val opened = Os.fstat(descriptor)
        check(OsConstants.S_ISREG(opened.st_mode) && opened.st_size == file.size) { "Received file changed." }
        checkNotNull(resolver.openOutputStream(destination, "w")) { "The selected folder is unavailable." }
    } catch (failure: Throwable) {
        // Setup owns the source until both adapters are handed to the copy.
        try {
            input.close()
        } catch (closeFailure: Throwable) {
            if (closeFailure !== failure) failure.addSuppressed(closeFailure)
        }
        throw failure
    }
    var lastProgress = SystemClock.elapsedRealtime()
    copy.copy(AndroidReceivedDocumentInput(input), AndroidReceivedDocumentOutput(output), file.size, {
        validateReceivedExport(file)
    }) { copied ->
        // Preserve the original100ms Main progress throttle and64 KiB writes.
        val now = SystemClock.elapsedRealtime()
        if (copied == file.size || now - lastProgress >= 100) {
            onProgress(copied)
            lastProgress = now
        }
    }
}
