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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.domain.model.ConnectionStatus
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

/** A connection has no desktop controls until there is a session to control. */
@Composable
internal fun SessionConnectionStage(
    status: ConnectionStatus,
    awaitingAuthentication: Boolean,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 360.dp).padding(24.dp).semantics { liveRegion = LiveRegionMode.Polite },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Icon(
                com.lumina.ui.components.home.OmarchyHomeIcons.Monitor,
                null,
                Modifier.size(32.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                when {
                    awaitingAuthentication -> "Waiting for sign-in"
                    status == ConnectionStatus.RECONNECTING -> "Reconnecting…"
                    status == ConnectionStatus.DISCONNECTED -> "Session ended"
                    else -> "Connecting…"
                },
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
            )
            if (!awaitingAuthentication) {
                Text(
                    if (status ==
                        ConnectionStatus.DISCONNECTED
                    ) {
                        "Return to your computers to connect again."
                    } else {
                        "Your desktop will appear here when it’s ready."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                if (status != ConnectionStatus.DISCONNECTED) {
                    LinearProgressIndicator(Modifier.width(120.dp).height(2.dp))
                }
                OmarchyTextButton(onClick = onCancel) {
                    Text(
                        if (status ==
                            ConnectionStatus.DISCONNECTED
                        ) {
                            "Back to computers"
                        } else {
                            "Cancel connection"
                        },
                    )
                }
            }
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
                    com.lumina.ui.components.OmarchyButton(onClick = onCancel, modifier = Modifier.heightIn(min = 40.dp)) {
                        Text(stringResource(Res.string.companion_got_it))
                    }
                } else if (failed) {
                    OmarchyTextButton(onClick = onCancel) { Text(stringResource(Res.string.ab_back_cd)) }
                    com.lumina.ui.components.OmarchyButton(onClick = onRetry, modifier = Modifier.heightIn(min = 40.dp)) {
                        Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Refresh, null, Modifier.size(16.dp))
                        Text(stringResource(Res.string.ux_try_again), Modifier.padding(start = 8.dp))
                    }
                } else {
                    com.lumina.ui.components.OmarchyOutlinedButton(onClick = onCancel, modifier = Modifier.heightIn(min = 40.dp)) {
                        Text(stringResource(Res.string.cancel))
                    }
                }
            }
        },
    ) {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                if (failed && !unpaired) {
                    com.lumina.ui.components.home.OmarchyHomeIcons.Warning
                } else {
                    com.lumina.ui.components.home.OmarchyHomeIcons.Computer
                },
                null,
                Modifier.size(24.dp),
                tint = when {
                    unpaired -> MaterialTheme.colorScheme.primary
                    failed -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            Text(
                when {
                    pictureUnavailable -> "Screen sharing unavailable"
                    unpaired -> "Pair with this computer first"
                    failed -> stringResource(Res.string.access_could_not_connect)
                    waitingForPicture -> "Starting screen sharing…"
                    status == ConnectionStatus.NEGOTIATING -> "Securing the connection…"
                    status == ConnectionStatus.RECONNECTING -> "Reconnecting…"
                    else -> "Connecting…"
                },
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp, letterSpacing = 0.sp),
                textAlign = TextAlign.Center,
            )
            Text(
                when {
                    failed -> errorMessage ?: "Check that the computer is awake and sharing is on."
                    waitingForPicture -> "Connected. Waiting for the computer’s screen."
                    slow -> "Still trying. Check the address, and that the computer is on and sharing."
                    pathLabel != null -> pathLabel
                    else -> "Reaching $title…"
                },
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, letterSpacing = 0.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            if (!failed) {
                LinearProgressIndicator(Modifier.padding(top = 6.dp).width(96.dp).height(2.dp))
            }
        }
    }
}

/**
 * A computer this device isn't paired with: ask the person there, like AnyDesk's accept
 * prompt but with no password to read out. Both screens show the same six-digit code, made
 * fresh for this request by both sides, so nobody in between can pose as the computer.
 */
@Composable
private fun AskToConnectDialog(
    title: String,
    access: com.lumina.ui.viewmodel.AccessAskUi?,
    onAsk: () -> Unit,
    onCancelAsk: () -> Unit,
    onBack: () -> Unit,
) {
    val waiting = access != null && access.error == null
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
        title = title,
        onDismiss = { if (waiting) onCancelAsk() else onBack() },
        maxPanelWidth = 420.dp,
        footer = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (waiting) {
                    com.lumina.ui.components.OmarchyOutlinedButton(onClick = onCancelAsk, modifier = Modifier.heightIn(min = 40.dp)) {
                        Text(stringResource(Res.string.cancel))
                    }
                } else {
                    OmarchyTextButton(onClick = onBack) { Text(stringResource(Res.string.ab_back_cd)) }
                    com.lumina.ui.components.OmarchyButton(onClick = onAsk, modifier = Modifier.heightIn(min = 40.dp)) {
                        Text(if (refused) "Ask again" else "Ask to connect")
                    }
                }
            }
        },
    ) {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                if (refused) {
                    com.lumina.ui.components.home.OmarchyHomeIcons.Warning
                } else {
                    com.lumina.ui.components.home.OmarchyHomeIcons.Computer
                },
                null,
                Modifier.size(24.dp),
                tint = if (refused) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
            Text(
                when {
                    refused && access?.declined == true -> stringResource(Res.string.access_not_allowed)
                    refused -> stringResource(Res.string.access_could_not_connect)
                    waiting && access?.code == null -> stringResource(Res.string.access_asking, name)
                    waiting -> stringResource(Res.string.access_waiting, name)
                    else -> stringResource(Res.string.access_ask)
                },
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 17.sp, letterSpacing = 0.sp),
                textAlign = TextAlign.Center,
            )
            Text(
                when {
                    refused -> access?.error.orEmpty()
                    waiting && access?.code == null -> stringResource(Res.string.access_reaching, name)
                    waiting -> stringResource(Res.string.access_compare, name)
                    else ->
                        stringResource(Res.string.access_not_paired, name)
                },
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 13.sp, letterSpacing = 0.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            val code = access?.code
            if (waiting && code != null) {
                val securityCodeDescription = stringResource(Res.string.access_security_code, spokenSecurityCode(code))
                Text(
                    code,
                    softWrap = false,
                    maxLines = 1,
                    style = MaterialTheme.typography.headlineSmall.copy(
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        letterSpacing = 1.sp,
                    ),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.semantics { contentDescription = securityCodeDescription },
                )
            }
            if (waiting) {
                LinearProgressIndicator(Modifier.padding(top = 6.dp).width(96.dp).height(2.dp))
            }
        }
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
