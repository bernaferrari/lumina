package com.lumina.ui.components.session

import com.lumina.ui.theme.LuminaIconSize
import com.lumina.ui.theme.LuminaCorners
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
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
import com.lumina.ui.res.*
import com.lumina.ui.text.fill
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource

/**
 * Shown while the host's lock screen is up: instead of a black or frozen picture, a clear
 * state and — behind the experimental `unlockLab` config flag — a password field.
 * [onUnlock] types the password into the lock screen and presses Enter; it is null when
 * there is no live input to type through. Without the field, the honest locked state
 * stays and the stream keyboard is the way to type the password (RVW-I).
 */
@Composable
internal fun CompanionLockScreen(
    hostName: String,
    onUnlock: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
    allowPasswordEntry: Boolean = false,
) {
    val l10nPasswordFor = stringResource(Res.string.session_password_for)
    val l10nUnlocking = stringResource(Res.string.session_unlocking)
    val l10nTypedIntoTheLock = stringResource(Res.string.session_typed_into_the_lock_screen_then)
    var password by remember { mutableStateOf("") }
    var sent by remember { mutableStateOf(false) }
    LaunchedEffect(sent) {
        if (sent) {
            delay(6_000)
            sent = false
        }
    }
    fun unlock() {
        val handler = onUnlock ?: return
        if (password.isEmpty() || !allowPasswordEntry) return
        handler(password)
        password = ""
        sent = true
    }
    Surface(
        modifier.widthIn(max = 380.dp).fillMaxWidth().padding(16.dp),
        shape = LuminaCorners.Pane,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            Modifier.padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(OmarchyHomeIcons.Lock, null, Modifier.size(LuminaIconSize.Hero), tint = MaterialTheme.colorScheme.primary)
            Text(
                stringResource(Res.string.sui_host_is_locked, hostName),
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
            )
            when {
                onUnlock == null -> Text(
                    stringResource(Res.string.ui_turn_on_screen_viewing_to_unlock_it_from_here_368e35),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                !allowPasswordEntry -> Text(
                    stringResource(Res.string.ui_type_your_password_on_the_stream_keyboard_to__6831a3),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                else -> {
                    ConnectionFormField(
                        value = password,
                        onValueChange = { password = it },
                        label = l10nPasswordFor.fill(hostName),
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                        onSubmit = ::unlock,
                        autoFocus = true,
                        supportingText = { FormFieldHint(if (sent) l10nUnlocking else l10nTypedIntoTheLock) },
                    )
                    OmarchyButton(
                        onClick = ::unlock,
                        enabled = password.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp),
                    ) {
                        Text(stringResource(Res.string.ui_unlock_4ac709))
                    }
                }
            }
        }
    }
}

/**
 * The host's new notifications slide in for a few seconds, newest on top. Those already
 * showing when the session opens are not replayed. Opt-in only (RVW-W): the session
 * shows these banners when the `notificationBanners` consent flag is on; the quiet
 * indicator and inbox are the default.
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

/**
 * Host notifications, quiet by default (RVW-W): a small indicator with the current
 * count opens an inbox listing what the host has. Banner popups stay off until the
 * user turns them on in the inbox. When the host could not read its notification
 * daemon ([available] false), that is shown as its own state — never as "no
 * notifications".
 */
@Composable
internal fun CompanionNotifications(
    notifications: List<DesktopCompanionNotification>?,
    available: Boolean,
    bannersEnabled: Boolean,
    onBannersEnabledChange: (Boolean) -> Unit,
    contentEnabled: Boolean = false,
    onContentEnabledChange: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier,
    /** When the header owns the bell, it passes the open state and no indicator is drawn here. */
    openFromHeader: Boolean? = null,
) {
    if (notifications == null) return
    var localOpen by remember { mutableStateOf(false) }
    val open = openFromHeader ?: localOpen
    Column(modifier, horizontalAlignment = Alignment.End) {
        if (openFromHeader == null) {
            CompanionNotificationIndicator(
                count = notifications.size,
                available = available,
                onToggle = { localOpen = !localOpen },
            )
        }
        AnimatedVisibility(
            open,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            CompanionNotificationInbox(
                notifications = notifications,
                available = available,
                bannersEnabled = bannersEnabled,
                onBannersEnabledChange = onBannersEnabledChange,
                contentEnabled = contentEnabled,
                onContentEnabledChange = onContentEnabledChange,
            )
        }
    }
}

@Composable
private fun CompanionNotificationIndicator(count: Int, available: Boolean, onToggle: () -> Unit) {
    val l10nNotifications = stringResource(Res.string.session_notifications)
    val l10nNotificationsUnavailable = stringResource(Res.string.session_notifications_unavailable)
    val quiet = available && count == 0
    Surface(
        // The click area is the 48dp minimum; the chip itself stays compact inside it.
        Modifier.clickable(role = Role.Button, onClick = onToggle).minimumInteractiveComponentSize(),
        shape = LuminaCorners.Pane,
        // An empty inbox stays findable but recedes; it floats over the remote's own bar.
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = if (quiet) 0.72f else 1f),
        border = BorderStroke(1.dp, if (available) MaterialTheme.colorScheme.outlineVariant else MaterialTheme.colorScheme.error),
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                if (available) OmarchyHomeIcons.Bell else OmarchyHomeIcons.Warning,
                if (available) l10nNotifications else l10nNotificationsUnavailable,
                Modifier.size(LuminaIconSize.Small),
                tint = when {
                    !available -> MaterialTheme.colorScheme.error
                    quiet -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> MaterialTheme.colorScheme.primary
                },
            )
            when {
                !available -> Text(
                    stringResource(Res.string.session_diagnostic_codec_unavailable),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
                count > 0 -> Text(
                    count.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun CompanionNotificationInbox(
    notifications: List<DesktopCompanionNotification>,
    available: Boolean,
    bannersEnabled: Boolean,
    onBannersEnabledChange: (Boolean) -> Unit,
    contentEnabled: Boolean,
    onContentEnabledChange: (Boolean) -> Unit,
) {
    val l10nShowMessageText = stringResource(Res.string.session_show_message_text)
    val l10nPopUpNewOnes = stringResource(Res.string.session_pop_up_new_ones)
    Surface(
        Modifier.width(320.dp),
        shape = LuminaCorners.Pane,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(Res.string.session_notifications), style = MaterialTheme.typography.titleSmall)
            when {
                !available -> Text(
                    stringResource(Res.string.ui_the_computer_s_notifications_couldn_t_be_read_2e4500),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // Content consent off is its own state (N06), never "no notifications":
                // the count stays on the indicator; what the host says is not shown.
                notifications.isEmpty() && !contentEnabled -> Text(
                    stringResource(Res.string.ui_message_text_is_hidden_for_this_computer_c11476),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                notifications.isEmpty() -> Text(
                    stringResource(Res.string.ui_no_notifications_cbce20),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                // Bodies were already stripped at the state boundary (N06); what
                // renders here is app names and placeholders, never content.
                else -> Column(
                    Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    notifications.forEach { notification -> NotificationCard(notification) }
                }
            }
            HorizontalDivider()
            NotificationPreferenceRow(l10nShowMessageText, contentEnabled, onContentEnabledChange)
            NotificationPreferenceRow(l10nPopUpNewOnes, bannersEnabled, onBannersEnabledChange)
        }
    }
}

/** The entire preference is one switch target, including its padding and visual switch. */
@Composable
internal fun NotificationPreferenceRow(title: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()
    val pressed by interaction.collectIsPressedAsState()
    val on = stringResource(Res.string.settings_on)
    val off = stringResource(Res.string.settings_off)
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .clip(LuminaCorners.Pane)
            .background(if (hovered || focused || pressed) colors.primary.copy(alpha = 0.10f) else Color.Transparent)
            .hoverable(interaction)
            .toggleable(
                value = checked,
                interactionSource = interaction,
                indication = null,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .semantics(mergeDescendants = true) {
                contentDescription = title
                stateDescription = if (checked) on else off
            }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        com.lumina.ui.components.settings.LuminaSwitch(checked, modifier = Modifier.clearAndSetSemantics {})
    }
}

@Composable
private fun NotificationCard(notification: DesktopCompanionNotification) {
    val l10nNotification = stringResource(Res.string.session_notification)
    Surface(
        Modifier.fillMaxWidth(),
        shape = LuminaCorners.Pane,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        // Mako-style: app, summary, body. No icon; the whole inbox is notifications.
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (notification.app.isNotBlank()) {
                    Text(
                        notification.app,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    notification.summary.ifBlank {
                        l10nNotification
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (notification.body.isNotBlank()) {
                    Text(
                        notification.body,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** The header's bell: quiet when the inbox is empty, a count when it isn't, a warning when unreadable. */
@Composable
internal fun CompanionNotificationBell(
    count: Int,
    available: Boolean,
    open: Boolean,
    onToggle: () -> Unit,
    tint: androidx.compose.ui.graphics.Color,
) {
    val l10nNotificationsUnavailable = stringResource(Res.string.session_notifications_unavailable)
    val l10nNotifications = stringResource(Res.string.session_notifications_2)
    val l10nNotifications2 = stringResource(Res.string.session_notifications)
    androidx.compose.material3.IconButton(onClick = onToggle) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                if (available) OmarchyHomeIcons.Bell else OmarchyHomeIcons.Warning,
                when {
                    !available -> l10nNotificationsUnavailable
                    count > 0 -> l10nNotifications.fill(count)
                    else -> l10nNotifications2
                },
                Modifier.size(LuminaIconSize.Medium),
                tint = when {
                    !available -> MaterialTheme.colorScheme.error
                    open || count > 0 -> MaterialTheme.colorScheme.primary
                    else -> tint
                },
            )
            if (available && count > 0) {
                // A dot, like Waybar's: the count is in the description and the inbox.
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 2.dp, y = (-1).dp)
                        .size(8.dp)
                        .background(MaterialTheme.colorScheme.surface, androidx.compose.foundation.shape.CircleShape)
                        .padding(1.5.dp)
                        .background(MaterialTheme.colorScheme.primary, androidx.compose.foundation.shape.CircleShape),
                )
            }
        }
    }
}
