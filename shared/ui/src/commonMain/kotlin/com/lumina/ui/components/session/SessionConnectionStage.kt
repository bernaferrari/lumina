package com.lumina.ui.components.session

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.domain.model.ConnectionStatus
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.components.modalAction
import com.lumina.ui.res.*
import com.lumina.ui.text.asString
import com.lumina.ui.text.fill
import org.jetbrains.compose.resources.stringResource

/**
 * A connection inside the session, before it has a picture (a reconnect, or a session opened
 * straight into its own window). It is the same panel as [SessionConnectDialog] over Home,
 * with the same words and the same Cancel, just not modal: the session's own controls stay
 * reachable around it.
 */
@Composable
internal fun SessionConnectionStage(
    status: ConnectionStatus,
    awaitingAuthentication: Boolean,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
    title: String? = null,
    pathLabel: String? = null,
    errorMessage: String? = null,
) {
    val ended = status == ConnectionStatus.DISCONNECTED
    Box(modifier.padding(16.dp), contentAlignment = Alignment.TopCenter) {
        com.lumina.ui.components.LuminaInlinePanel(
            title = title,
            maxWidth = 420.dp,
            footer = when {
                awaitingAuthentication -> null
                ended -> (
                    {
                        com.lumina.ui.components.OmarchyButton(onClick = onCancel, modifier = Modifier.modalAction()) {
                            Text(stringResource(Res.string.session_exit_session))
                        }
                    }
                    )
                else -> (
                    {
                        OmarchyTextButton(onClick = onCancel, modifier = Modifier.modalAction()) {
                            Text(stringResource(Res.string.cancel))
                        }
                    }
                    )
            },
        ) {
            ConnectionStatusBlock(
                icon = com.lumina.ui.components.home.OmarchyHomeIcons.Computer,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                headline = when {
                    awaitingAuthentication -> stringResource(Res.string.session_waiting_for_sign_in)
                    status == ConnectionStatus.RECONNECTING -> stringResource(Res.string.session_reconnecting)
                    status == ConnectionStatus.NEGOTIATING -> stringResource(Res.string.session_securing_the_connection)
                    ended -> stringResource(Res.string.session_session_ended)
                    else -> stringResource(Res.string.session_connecting)
                },
                detail = when {
                    awaitingAuthentication -> null
                    ended -> stringResource(Res.string.session_return_to_your_computers_to_connect)
                    !errorMessage.isNullOrBlank() -> errorMessage
                    pathLabel != null -> pathLabel
                    else -> stringResource(Res.string.session_your_desktop_will_appear_here_when)
                },
                progress = !ended,
            )
        }
    }
}

/**
 * What a connection is doing: an icon, a one-line headline and what it means. Start-aligned
 * like every other dialog body, so a long explanation reads as a paragraph.
 */
@Composable
private fun ConnectionStatusBlock(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: androidx.compose.ui.graphics.Color,
    headline: String,
    detail: String?,
    progress: Boolean,
    extra: (@Composable () -> Unit)? = null,
) {
    Column(
        Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(20.dp), tint = tint)
            Text(headline, style = MaterialTheme.typography.titleMedium.copy(fontSize = 16.sp, letterSpacing = 0.sp))
        }
        if (detail != null) {
            Text(
                detail,
                style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 20.sp, letterSpacing = 0.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        extra?.invoke()
        if (progress) {
            LinearProgressIndicator(Modifier.padding(top = 6.dp).fillMaxWidth().height(2.dp))
        }
    }
}

/**
 * Connecting, as a dialog over the computer list. The session only takes over the window
 * once it has a picture; until then Cancel simply returns to the list underneath.
 */
@Composable
internal fun SessionConnectDialog(
    title: String,
    pathLabel: String?,
    status: ConnectionStatus,
    errorMessage: String?,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    waitingForPicture: Boolean = false,
    pictureUnavailable: Boolean = false,
    access: com.lumina.ui.viewmodel.AccessAskUi? = null,
    onAsk: (() -> Unit)? = null,
    onCancelAsk: () -> Unit = {},
) {
    val failed = status == ConnectionStatus.ERROR
    // Not an error so much as a first step: say what to do, and don't offer a retry that can't work.
    val unpaired = failed && errorMessage == com.lumina.ui.viewmodel.NOT_PAIRED_MESSAGE
    if (unpaired && onAsk != null) {
        AskToConnectDialog(title, access, onAsk = onAsk, onCancelAsk = onCancelAsk, onBack = onCancel)
        return
    }
    // After a while with no answer, say what usually causes it instead of spinning forever.
    var slow by remember(status) { mutableStateOf(false) }
    LaunchedEffect(status) {
        if (!failed) {
            kotlinx.coroutines.delay(8_000)
            slow = true
        }
    }
    com.lumina.ui.components.LuminaConnectionDialog(
        title = title,
        onDismiss = onCancel,
        maxPanelWidth = 420.dp,
        footer = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (unpaired) {
                    com.lumina.ui.components.OmarchyButton(onClick = onCancel, modifier = Modifier.modalAction()) {
                        Text(stringResource(Res.string.companion_got_it))
                    }
                } else if (failed) {
                    OmarchyTextButton(onClick = onCancel, modifier = Modifier.modalAction()) { Text(stringResource(Res.string.ab_back_cd)) }
                    com.lumina.ui.components.OmarchyButton(onClick = onRetry, modifier = Modifier.modalAction()) {
                        Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Refresh, null, Modifier.size(16.dp))
                        Text(stringResource(Res.string.ux_try_again), Modifier.padding(start = 8.dp))
                    }
                } else {
                    OmarchyTextButton(onClick = onCancel, modifier = Modifier.modalAction()) { Text(stringResource(Res.string.cancel)) }
                }
            }
        },
    ) {
        ConnectionStatusBlock(
            icon = if (failed && !unpaired) {
                com.lumina.ui.components.home.OmarchyHomeIcons.Warning
            } else {
                com.lumina.ui.components.home.OmarchyHomeIcons.Computer
            },
            tint = when {
                unpaired -> MaterialTheme.colorScheme.primary
                failed -> MaterialTheme.colorScheme.error
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            },
            headline = when {
                pictureUnavailable -> stringResource(Res.string.session_screen_sharing_unavailable)
                unpaired -> stringResource(Res.string.session_pair_with_this_computer_first)
                failed -> stringResource(Res.string.access_could_not_connect)
                waitingForPicture -> stringResource(Res.string.session_starting_screen_sharing)
                status == ConnectionStatus.RECONNECTING -> stringResource(Res.string.session_reconnecting)
                status == ConnectionStatus.NEGOTIATING -> stringResource(Res.string.session_securing_the_connection)
                else -> stringResource(Res.string.session_connecting)
            },
            detail = when {
                failed -> errorMessage ?: stringResource(Res.string.session_check_that_the_computer_is_awake)
                waitingForPicture -> stringResource(Res.string.session_connected_waiting_for_the_computer_s)
                !errorMessage.isNullOrBlank() -> errorMessage
                slow -> stringResource(Res.string.session_still_trying_check_the_address_and)
                pathLabel != null -> pathLabel
                else -> stringResource(Res.string.session_reaching).fill(title)
            },
            progress = !failed,
        )
    }
}

/**
 * A computer this device isn't paired with: ask the person there, like AnyDesk's accept
 * prompt but with no password to read out. Both screens show the same six-digit code, made
 * fresh for this request by both sides, so nobody in between can pose as the computer.
 *
 * The panel is titled by what it does ("Ask to connect"); the computer's name is said once,
 * in the headline, rather than in both the title and the headline.
 */
@Composable
private fun AskToConnectDialog(
    title: String,
    access: com.lumina.ui.viewmodel.AccessAskUi?,
    onAsk: () -> Unit,
    onCancelAsk: () -> Unit,
    onBack: () -> Unit,
) {
    val l10nAskToConnect = stringResource(Res.string.session_ask_to_connect)
    // Asking costs nothing and the person at the computer decides, so opening a computer
    // that isn't paired asks right away: no "Ask to connect?" step before it.
    var asked by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!asked && access == null) {
            asked = true
            onAsk()
        }
    }
    // Until the request is under way, read as asking rather than flashing a question.
    val waiting = access == null || access.error == null
    val refused = access?.error != null
    // A typed address isn't a name; say "the computer" rather than "Waiting for 192.168.0.169:4435".
    val name = if (title.any(Char::isDigit) &&
        (':' in title || title.count { it == '.' } >= 3)
    ) {
        stringResource(Res.string.access_computer)
    } else {
        title
    }
    com.lumina.ui.components.LuminaConnectionDialog(
        title = l10nAskToConnect,
        onDismiss = {
            if (waiting) onCancelAsk()
            onBack()
        },
        maxPanelWidth = 420.dp,
        footer = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (waiting) {
                    // Cancel withdraws the question and leaves; there is no step to return to.
                    OmarchyTextButton(
                        onClick = {
                            onCancelAsk()
                            onBack()
                        },
                        modifier = Modifier.modalAction(),
                    ) { Text(stringResource(Res.string.cancel)) }
                } else {
                    OmarchyTextButton(onClick = onBack, modifier = Modifier.modalAction()) { Text(stringResource(Res.string.ab_back_cd)) }
                    com.lumina.ui.components.OmarchyButton(onClick = onAsk, modifier = Modifier.modalAction()) {
                        Text(stringResource(Res.string.session_ask_again))
                    }
                }
            }
        },
    ) {
        val code = access?.code
        ConnectionStatusBlock(
            icon = if (refused) {
                com.lumina.ui.components.home.OmarchyHomeIcons.Warning
            } else {
                com.lumina.ui.components.home.OmarchyHomeIcons.Computer
            },
            tint = if (refused) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            headline = when {
                refused && access.declined == true -> stringResource(Res.string.access_not_allowed)
                refused -> stringResource(Res.string.access_could_not_connect)
                access?.code == null -> stringResource(Res.string.access_asking, name)
                else -> stringResource(Res.string.access_waiting, name)
            },
            detail = when {
                refused -> access.error.asString()
                access?.code == null -> stringResource(Res.string.access_reaching, name)
                else -> stringResource(Res.string.access_compare, name)
            },
            progress = waiting,
            extra = if (waiting && code != null) {
                {
                    val securityCodeDescription = stringResource(Res.string.access_security_code, spokenSecurityCode(code))
                    Text(
                        code,
                        softWrap = false,
                        maxLines = 1,
                        style = MaterialTheme.typography.headlineSmall.copy(
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                            letterSpacing = 2.sp,
                        ),
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(vertical = 4.dp).semantics { contentDescription = securityCodeDescription },
                    )
                }
            } else {
                null
            },
        )
    }
}

/** "123 456" → "1 2 3 4 5 6": screen readers read digits to compare, not one large number. */
internal fun spokenSecurityCode(code: String): String = code.filter(Char::isDigit).toList().joinToString(" ")

/** Initial connection stays over Home until the current stream has a picture to show. */
@Composable
internal fun SessionConnectionPresentation(
    title: String,
    pathLabel: String?,
    status: ConnectionStatus,
    errorMessage: String?,
    overHome: Boolean,
    awaitingAuthentication: Boolean,
    awaitFirstPicture: Boolean,
    pictureAvailable: Boolean,
    pictureError: String?,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onReady: () -> Unit,
    pictureRequiresPresentationSurface: Boolean = false,
    access: com.lumina.ui.viewmodel.AccessAskUi? = null,
    onAsk: (() -> Unit)? = null,
    onCancelAsk: () -> Unit = {},
) {
    // A surface-dependent decoder needs the session UI to mount before it can
    // produce a picture. Desktop native/VNC/RDP decode before presentation.
    val waitingForPicture = status == ConnectionStatus.CONNECTED &&
        awaitFirstPicture &&
        !pictureRequiresPresentationSurface &&
        !pictureAvailable
    val ready = status == ConnectionStatus.CONNECTED && !waitingForPicture
    LaunchedEffect(ready) { if (ready) onReady() }
    var leaving by remember { mutableStateOf(false) }
    if (!overHome || awaitingAuthentication || leaving || status == ConnectionStatus.DISCONNECTED) return
    SessionConnectDialog(
        title = title,
        pathLabel = pathLabel,
        status = if (waitingForPicture && pictureError != null) ConnectionStatus.ERROR else status,
        errorMessage = if (waitingForPicture) pictureError else errorMessage,
        onCancel = {
            leaving = true
            onCancel()
        },
        onRetry = onRetry,
        waitingForPicture = waitingForPicture && pictureError == null,
        pictureUnavailable = waitingForPicture && pictureError != null,
        access = access,
        onAsk = onAsk,
        onCancelAsk = onCancelAsk,
    )
}
