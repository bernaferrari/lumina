package com.lumina.ui.components.session

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.lumina.engine.protocol.*
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.sunshine.SunshineInputEvent
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

/**
 * What floats over the deck regardless of tools: the notification inbox and banners
 * (with the session's status surfaces), the lock screen, and the held-Super badge.
 */
@Composable
internal fun BoxScope.SessionDeckStatusLayer(
    snapshot: DesktopCompanionSnapshot?,
    hostName: String?,
    superHeld: Boolean,
    notificationsOpen: Boolean,
    notificationBanners: Boolean,
    onNotificationBannersChange: (Boolean) -> Unit,
    notificationContent: Boolean,
    onNotificationContentChange: (Boolean) -> Unit,
    sessionStatusOverlay: (@Composable () -> Unit)?,
    literalGate: StreamKeyboardGate,
    watchOnly: Boolean,
    unlockLab: Boolean,
    sendLiteral: (List<SunshineInputEvent>) -> Unit,
    onStatusOverlayHeight: (Dp) -> Unit,
) {
    val l10nThisComputer = stringResource(Res.string.session_this_computer)
    val scheme = MaterialTheme.colorScheme
    val accent = scheme.primary
    val bg = scheme.background
    val density = LocalDensity.current
    Column(
        modifier = Modifier.align(Alignment.TopEnd).padding(top = 60.dp, end = 12.dp).zIndex(3f)
            .onGloballyPositioned { onStatusOverlayHeight(with(density) { it.size.height.toDp() }) },
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.End,
    ) {
        // Quiet by default: indicator and inbox only for a readable companion daemon.
        if (snapshot?.supported == true && snapshot.notificationsAvailable) {
            CompanionNotifications(
                openFromHeader = notificationsOpen,
                notifications = snapshot.notifications,
                available = snapshot.notificationsAvailable,
                bannersEnabled = notificationBanners,
                onBannersEnabledChange = onNotificationBannersChange,
                contentEnabled = notificationContent,
                onContentEnabledChange = onNotificationContentChange,
            )
        }
        sessionStatusOverlay?.invoke()
        if (notificationBanners && snapshot?.supported == true) {
            CompanionNotificationToasts(snapshot.notifications)
        }
    }
    if (snapshot?.locked == true) {
        // Unlocking rides whichever literal route is live, video or not.
        Box(
            Modifier.fillMaxSize().zIndex(4f).background(bg.copy(alpha = 0.72f)),
            contentAlignment = Alignment.Center,
        ) {
            CompanionLockScreen(
                hostName = hostName ?: l10nThisComputer,
                onUnlock = literalGate.takeIf { it.enabled && !watchOnly }?.let {
                    { password -> sendLiteral(streamTextSubmission(password) + streamKeyChord(0x0D)) }
                },
                allowPasswordEntry = unlockLab,
            )
        }
    }
    androidx.compose.animation.AnimatedVisibility(
        visible = superHeld && snapshot?.supported == true,
        enter = androidx.compose.animation.fadeIn(),
        exit = androidx.compose.animation.fadeOut(),
        modifier = Modifier.align(Alignment.TopCenter).padding(top = 64.dp).zIndex(2f),
    ) {
        Row(
            Modifier.background(
                accent,
                androidx.compose.foundation.shape.RoundedCornerShape(3.dp),
            ).padding(horizontal = 10.dp, vertical = 5.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                com.lumina.ui.components.home.OmarchyHomeIcons.Command,
                null,
                Modifier.size(13.dp),
                tint = scheme.onPrimary,
            )
            Text(
                stringResource(Res.string.ui_super_f6889f),
                style = MaterialTheme.typography.labelMedium,
                color = scheme.onPrimary,
            )
        }
    }
}
