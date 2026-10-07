package com.lumina.ui.platform

import android.app.Activity
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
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
    var savingProgress by mutableStateOf(0f)
    var cancelling by mutableStateOf(false)
    var done = false
        private set
    fun complete(result: Result<ReceivedFileExportOutcome>) {
        if (done) return
        done = true
        CoroutineScope(Dispatchers.Main).launch {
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
            copyJob?.cancelAndJoin()
            complete(Result.success(ReceivedFileExportOutcome.Cancelled))
        }
    }
}

class ReceivedFileExportActivity : ComponentActivity() {
    internal companion object {
        val requests = mutableMapOf<String, AndroidReceivedExportRequest>()
    }
    private var request: AndroidReceivedExportRequest? = null
    private val save = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val destination = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
        val pending = request?.takeUnless { it.done } ?: return@registerForActivityResult
        if (destination == null) {
            pending.complete(Result.success(ReceivedFileExportOutcome.Cancelled))
        } else {
            pending.phase = AndroidReceivedExportPhase.Copying
            pending.savingProgress = 0f
            pending.copyJob = lifecycleScope.launch {
                try {
                    copySnapshot(pending.file, destination) { copied ->
                        withContext(Dispatchers.Main) {
                            pending.savingProgress = if (pending.file.size == 0L) 1f else (copied.toDouble() / pending.file.size).toFloat()
                        }
                    }
                    pending.complete(Result.success(ReceivedFileExportOutcome.Saved))
                } catch (cancelled: CancellationException) {
                    removeNewDocument(destination)
                    pending.complete(Result.success(ReceivedFileExportOutcome.Cancelled))
                    throw cancelled
                } catch (failure: Exception) {
                    removeNewDocument(destination)
                    pending.complete(
                        Result.failure(ReceivedFileExportFailure("Couldn't save this file. Check free space and try again.", failure)),
                    )
                }
            }
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val token = intent.getStringExtra(RECEIVED_EXPORT_REQUEST)
        val pending = requests[token]
        if (pending == null || pending.done) {
            finish()
            return
        }
        request = pending
        pending.activity = this
        setContent {
            LuminaTheme {
                when (pending.phase) {
                    AndroidReceivedExportPhase.Choices -> ReceivedFileActionsDialog(
                        name = pending.file.path.name,
                        onSave = { launchSave(pending) },
                        onShare = { if (!pending.done) share(pending) },
                        onCancel = { pending.complete(Result.success(ReceivedFileExportOutcome.Cancelled)) },
                    )
                    AndroidReceivedExportPhase.Copying -> ReceivedFileSaveDialog(
                        pending.file.path.name,
                        pending.savingProgress,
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
    }
    private fun launchSave(pending: AndroidReceivedExportRequest) {
        if (pending.done || pending.phase != AndroidReceivedExportPhase.Choices) return
        pending.phase = AndroidReceivedExportPhase.DestinationPicker
        try {
            save.launch(
                Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = mimeType(pending.file.path.name)
                    putExtra(Intent.EXTRA_TITLE, pending.file.path.name)
                },
            )
        } catch (failure: Exception) {
            pending.complete(Result.failure(ReceivedFileExportFailure("Couldn't open Save. Try another device folder.", failure)))
        }
    }
    override fun onDestroy() {
        if (isFinishing) request?.cancel()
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
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = mimeType(pending.file.path.name)
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newRawUri("Received file", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(share, "Share file"))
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
                pending.complete(Result.failure(ReceivedFileExportFailure("Couldn't open Share. Try again.", failure)))
            }
        }
    }
    private fun mimeType(name: String): String = MimeTypeMap.getSingleton()
        .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase(Locale.ROOT)) ?: "application/octet-stream"

    private suspend fun copySnapshot(file: ReceivedFileExportLease, destination: Uri, onProgress: suspend (Long) -> Unit) =
        withContext(Dispatchers.IO) {
            validateReceivedExport(file)
            // An OS-selected new document is the only destination; no broad storage permission is requested.
            val descriptor = Os.open(file.path.toString(), OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
            FileInputStream(descriptor).use { input ->
                val opened = Os.fstat(descriptor)
                check(OsConstants.S_ISREG(opened.st_mode) && opened.st_size == file.size) { "Received file changed." }
                contentResolver.openOutputStream(destination, "w").use { output ->
                    checkNotNull(output) { "The selected folder is unavailable." }
                    val buffer = ByteArray(65_536)
                    var copied = 0L
                    var lastProgress = SystemClock.elapsedRealtime()
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        check(count.toLong() <= file.size - copied) { "Received file changed." }
                        output.write(buffer, 0, count)
                        copied += count
                        // Progress must not add a main-thread round trip for every 64 KiB write.
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastProgress >= 100 && copied < file.size) {
                            onProgress(copied)
                            lastProgress = now
                        }
                    }
                    check(copied == file.size) { "Received file is incomplete." }
                    output.flush()
                    validateReceivedExport(file)
                }
            }
            onProgress(file.size)
        }
    private suspend fun removeNewDocument(uri: Uri) = withContext(NonCancellable + Dispatchers.IO) {
        runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
        Unit
    }
}
