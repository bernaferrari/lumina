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
import com.lumina.ui.res.Res
import com.lumina.ui.res.platform_check_this_save
import com.lumina.ui.res.platform_couldn_t_check_interrupted_saves_try
import com.lumina.ui.res.platform_couldn_t_dismiss_this_notice_try
import com.lumina.ui.res.platform_dismiss_notice
import com.lumina.ui.res.platform_dismissing
import com.lumina.ui.res.platform_later
import com.lumina.ui.res.platform_retry
import com.lumina.ui.res.platform_save_recovery_unavailable
import com.lumina.ui.res.platform_saving_was_interrupted_check_the_location
import com.lumina.ui.res.platform_saving_was_interrupted_if_you_chose
import com.lumina.ui.text.fill
import com.lumina.ui.theme.LuminaTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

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
    val l10nCouldnTDismissThis = stringResource(Res.string.platform_couldn_t_dismiss_this_notice_try)
    val l10nSaveRecoveryUnavailable = stringResource(Res.string.platform_save_recovery_unavailable)
    val l10nCouldnTCheckInterrupted = stringResource(Res.string.platform_couldn_t_check_interrupted_saves_try)
    val l10nLater = stringResource(Res.string.platform_later)
    val l10nRetry = stringResource(Res.string.platform_retry)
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
            failureMessage = if (failed) l10nCouldnTDismissThis else null,
        )
    } else if (failed && !AndroidReceivedSaveRecoverySession.deferReadFailure) {
        OmarchyAlertDialog(
            onDismissRequest = { AndroidReceivedSaveRecoverySession.deferReadFailure = true },
            title = { Text(l10nSaveRecoveryUnavailable) },
            text = { Text(l10nCouldnTCheckInterrupted) },
            dismissButton = {
                OmarchyTextButton(onClick = { AndroidReceivedSaveRecoverySession.deferReadFailure = true }) { Text(l10nLater) }
            },
            confirmButton = { OmarchyTextButton(onClick = { revision++ }) { Text(l10nRetry) } },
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
    val l10nCheckThisSave = stringResource(Res.string.platform_check_this_save)
    val l10nSavingWasInterruptedCheck = stringResource(Res.string.platform_saving_was_interrupted_check_the_location)
    val l10nSavingWasInterruptedIf = stringResource(Res.string.platform_saving_was_interrupted_if_you_chose)
    val l10nLater = stringResource(Res.string.platform_later)
    val l10nDismissing = stringResource(Res.string.platform_dismissing)
    val l10nDismissNotice = stringResource(Res.string.platform_dismiss_notice)
    OmarchyAlertDialog(
        onDismissRequest = { if (!busy) onLater() },
        title = { Text(l10nCheckThisSave) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    if (destinationChosen) {
                        l10nSavingWasInterruptedCheck.fill(name)
                    } else {
                        l10nSavingWasInterruptedIf.fill(name)
                    },
                )
                failureMessage?.let { Text(it) }
            }
        },
        dismissButton = { OmarchyTextButton(onClick = onLater, enabled = !busy) { Text(l10nLater) } },
        confirmButton = {
            OmarchyTextButton(onClick = onDismissNotice, enabled = !busy) { Text(if (busy) l10nDismissing else l10nDismissNotice) }
        },
    )
}
