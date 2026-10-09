package com.lumina.ui.platform

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.lumina.ui.components.OmarchyAlertDialog
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.theme.LuminaTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Only this process's UI deferrals; no document access or durable success assertions. */
internal object AndroidReceivedSaveRecoverySession {
    var restoredActivityVisible by mutableStateOf(false)
    var deferred by mutableStateOf(emptySet<String>())
    var deferReadFailure by mutableStateOf(false)
}

/** Cold-start notices are available even if Android does not restore the export Activity. */
@Composable
fun InterruptedReceivedSavesRecovery() {
    LuminaTheme { InterruptedReceivedSavesRecoveryContent() }
}

@Composable
private fun InterruptedReceivedSavesRecoveryContent() {
    val context = LocalContext.current.applicationContext
    val journal = remember(context) { AndroidReceivedSaveJournal.get(context) }
    var notices by remember { mutableStateOf<List<ReceivedSaveIntentNotice>>(emptyList()) }
    var failed by remember { mutableStateOf(false) }
    var revision by remember { mutableStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(revision) {
        try {
            notices = journal.notices()
            failed = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }
    if (AndroidReceivedSaveRecoverySession.restoredActivityVisible) return
    val notice = notices.firstOrNull {
        it.id !in AndroidReceivedSaveRecoverySession.deferred &&
            it.id !in ReceivedFileExportActivity.requests
    }
    if (notice != null) {
        InterruptedReceivedSaveNoticeDialog(
            notice.name,
            notice.destinationChosen,
            busy,
            onLater = { AndroidReceivedSaveRecoverySession.deferred += notice.id },
            onDismissNotice = {
                if (!busy) {
                    scope.launch {
                        busy = true
                        try {
                            journal.acknowledge(notice.id)
                            notices = notices.filterNot { it.id == notice.id }
                            failed = false
                            revision++
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            failed = true
                        } finally {
                            busy = false
                        }
                    }
                }
            },
            failureMessage = if (failed) "Couldn’t dismiss this notice. Try again." else null,
        )
    } else if (failed && !AndroidReceivedSaveRecoverySession.deferReadFailure) {
        OmarchyAlertDialog(
            onDismissRequest = { AndroidReceivedSaveRecoverySession.deferReadFailure = true },
            title = { Text("Save recovery unavailable") },
            text = { Text("Couldn’t check interrupted saves. Try again.") },
            dismissButton = {
                OmarchyTextButton(onClick = { AndroidReceivedSaveRecoverySession.deferReadFailure = true }) { Text("Later") }
            },
            confirmButton = { OmarchyTextButton(onClick = { revision++ }) { Text("Retry") } },
        )
    }
}

@Composable
internal fun InterruptedReceivedSaveNoticeDialog(
    name: String,
    destinationChosen: Boolean,
    busy: Boolean,
    onLater: () -> Unit,
    onDismissNotice: () -> Unit,
    failureMessage: String? = null,
) {
    OmarchyAlertDialog(
        onDismissRequest = { if (!busy) onLater() },
        title = { Text("Check this Save") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    if (destinationChosen) {
                        "Saving $name was interrupted. Check the location you chose before saving or downloading again."
                    } else {
                        "Saving $name was interrupted. If you chose a location, check for the file there before saving or downloading again."
                    },
                )
                failureMessage?.let { Text(it) }
            }
        },
        dismissButton = { OmarchyTextButton(onClick = onLater, enabled = !busy) { Text("Later") } },
        confirmButton = {
            OmarchyTextButton(onClick = onDismissNotice, enabled = !busy) { Text(if (busy) "Dismissing…" else "Dismiss notice") }
        },
    )
}
