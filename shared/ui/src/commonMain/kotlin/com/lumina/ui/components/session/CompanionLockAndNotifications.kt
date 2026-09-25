package com.lumina.ui.components.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.engine.protocol.DesktopCompanionNotification
import com.lumina.ui.components.ConnectionFormField
import com.lumina.ui.components.FormFieldHint
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.home.OmarchyHomeIcons
import kotlinx.coroutines.delay

/**
 * Shown while the host's lock screen is up: instead of a black or frozen picture, a clear
 * state and a password field. [onUnlock] types the password into the lock screen and
 * presses Enter; it is null when there is no live input to type through.
 */
@Composable
internal fun CompanionLockScreen(hostName: String, onUnlock: ((String) -> Unit)?, modifier: Modifier = Modifier) {
    var password by remember { mutableStateOf("") }
    var sent by remember { mutableStateOf(false) }
    LaunchedEffect(sent) {
        if (sent) {
            delay(6_000)
            sent = false
        }
    }
    fun unlock() {
        if (password.isEmpty() || onUnlock == null) return
        onUnlock(password)
        password = ""
        sent = true
    }
    Surface(
        modifier.widthIn(max = 380.dp).fillMaxWidth().padding(16.dp),
        shape = RoundedCornerShape(4.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(OmarchyHomeIcons.Lock, null, Modifier.size(28.dp), tint = MaterialTheme.colorScheme.primary)
            Text("$hostName is locked", style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
            if (onUnlock == null) {
                Text(
                    "Turn on screen viewing to unlock it from here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            } else {
                ConnectionFormField(
                    value = password,
                    onValueChange = { password = it },
                    label = "Password for $hostName",
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    onSubmit = ::unlock,
                    autoFocus = true,
                    supportingText = { FormFieldHint(if (sent) "Unlocking…" else "Typed into the lock screen, then Enter.") },
                )
                OmarchyButton(
                    onClick = ::unlock,
                    enabled = password.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                ) {
                    Text("Unlock")
                }
            }
        }
    }
}

/**
 * The host's new notifications slide in for a few seconds, newest on top. Those already
 * showing when the session opens are not replayed.
 */
@Composable
internal fun CompanionNotificationToasts(notifications: List<DesktopCompanionNotification>?, modifier: Modifier = Modifier) {
    val seen = remember { mutableSetOf<Long>() }
    var primed by remember { mutableStateOf(false) }
    val showing = remember { mutableStateListOf<DesktopCompanionNotification>() }
    LaunchedEffect(notifications) {
        val current = notifications ?: return@LaunchedEffect
        if (!primed) {
            seen += current.map { it.id }
            primed = true
            return@LaunchedEffect
        }
        current.filter { seen.add(it.id) }.forEach { showing.add(0, it) }
        while (showing.size > 3) showing.removeAt(showing.lastIndex)
    }
    Column(modifier.width(320.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        showing.toList().forEach { notification ->
            key(notification.id) {
                var visible by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) {
                    visible = true
                    delay(6_000)
                    visible = false
                    delay(300)
                    showing.remove(notification)
                }
                AnimatedVisibility(visible, enter = slideInHorizontally { it / 2 } + fadeIn(), exit = fadeOut()) {
                    NotificationCard(notification)
                }
            }
        }
    }
}

@Composable
private fun NotificationCard(notification: DesktopCompanionNotification) {
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(4.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
    ) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Icon(OmarchyHomeIcons.Bell, null, Modifier.padding(top = 2.dp).size(15.dp), tint = MaterialTheme.colorScheme.primary)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (notification.app.isNotBlank()) {
                    Text(
                        notification.app,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    notification.summary.ifBlank {
                        "Notification"
                    },
                    style = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (notification.body.isNotBlank()) {
                    Text(
                        notification.body,
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
