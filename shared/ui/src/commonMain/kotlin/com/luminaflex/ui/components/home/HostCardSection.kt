package com.luminaflex.ui.components.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.components.LuminaContinueDeviceCard
import com.luminaflex.ui.components.LuminaErrorCard
import com.luminaflex.ui.components.LuminaExpressiveSurface
import com.luminaflex.ui.components.OmarchyTextButton
import com.luminaflex.ui.platform.HostModeButton
import com.luminaflex.ui.platform.homeShareLinkLabel
import com.luminaflex.ui.platform.homeViewerSubtitle
import com.luminaflex.ui.platform.requestHostOnboarding
import com.luminaflex.ui.platform.showHostProminentOnHome
import com.luminaflex.ui.platform.supportsHostMode
import com.luminaflex.ui.res.*
import com.luminaflex.ui.viewmodel.HomeState
import org.jetbrains.compose.resources.stringResource

/**
 * Host-mode onboarding + welcome header. Either invites the user to share this
 * computer (host mode) or to connect to a remote one. Extracted from
 * [com.luminaflex.ui.screens.HomeScreen].
 */
@Composable
internal fun HomeWelcomeHeader(canShareInvitation: Boolean = false, onShareInvitation: () -> Unit = {}) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (showHostProminentOnHome && supportsHostMode) {
            Text(
                text = stringResource(Res.string.home_share_this_computer),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(Res.string.home_share_subtitle),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            HostModeButton(modifier = Modifier.padding(top = 8.dp))
            if (canShareInvitation) {
                OmarchyTextButton(
                    onClick = onShareInvitation,
                    modifier = Modifier.padding(top = 2.dp),
                ) {
                    Text(stringResource(Res.string.home_share_invitation))
                }
            }
        } else {
            Text(
                text = stringResource(Res.string.home_connect_header),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = homeViewerSubtitle(),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (supportsHostMode && !showHostProminentOnHome) {
                OmarchyTextButton(
                    onClick = { requestHostOnboarding() },
                    modifier = Modifier.padding(top = 4.dp),
                ) {
                    Text(homeShareLinkLabel())
                }
            }
            if (canShareInvitation) {
                OmarchyTextButton(
                    onClick = onShareInvitation,
                    modifier = Modifier.padding(top = 2.dp),
                ) {
                    Text(stringResource(Res.string.home_share_invitation))
                }
            }
        }
    }
}

/**
 * Header section items for the narrow [LazyColumn] layout: welcome header,
 * "continue last device" card, and an error banner if present.
 */
internal fun LazyListScope.homeHeaderItems(
    state: HomeState,
    wideLayout: Boolean,
    onDiscover: () -> Unit,
    onRetry: () -> Unit,
    onDismissError: () -> Unit,
    onTailscale: () -> Unit,
    onManualConnect: (String) -> Unit,
    onRelayConnect: (String, String) -> Unit,
    onContinueLastDevice: (String) -> Unit,
    onShareInvitation: () -> Unit,
) {
    item {
        LuminaExpressiveSurface {
            HomeWelcomeHeader(
                canShareInvitation = !state.relayDeviceId.isNullOrBlank(),
                onShareInvitation = onShareInvitation,
            )
        }
    }

    if (!state.isAutoConnecting) {
        val lastId = state.settings.lastConnectedHostId
        val lastName = state.settings.lastConnectedHostName
        if (!lastId.isNullOrBlank() && !lastName.isNullOrBlank()) {
            item {
                LuminaContinueDeviceCard(
                    deviceName = lastName,
                    onContinue = { onContinueLastDevice(lastId) },
                )
            }
        }
    }

    if (state.error != null) {
        item {
            LuminaErrorCard(
                message = state.error,
                onRetry = onRetry,
                onDismiss = onDismissError,
            )
        }
    }
}

/**
 * Header section items for the wide [LazyVerticalGrid] layout — same content as
 * the list variant but each item spans the full grid width.
 */
@Suppress("UNUSED_PARAMETER")
internal fun LazyGridScope.homeHeaderItems(
    state: HomeState,
    wideLayout: Boolean,
    onDiscover: () -> Unit,
    onRetry: () -> Unit,
    onDismissError: () -> Unit,
    onTailscale: () -> Unit,
    onManualConnect: (String) -> Unit,
    onRelayConnect: (String, String) -> Unit,
    onContinueLastDevice: (String) -> Unit,
    onShareInvitation: () -> Unit,
) {
    item(span = { GridItemSpan(2) }) {
        LuminaExpressiveSurface {
            HomeWelcomeHeader(
                canShareInvitation = !state.relayDeviceId.isNullOrBlank(),
                onShareInvitation = onShareInvitation,
            )
        }
    }

    if (!state.isAutoConnecting) {
        val lastId = state.settings.lastConnectedHostId
        val lastName = state.settings.lastConnectedHostName
        if (!lastId.isNullOrBlank() && !lastName.isNullOrBlank()) {
            item(span = { GridItemSpan(2) }) {
                LuminaContinueDeviceCard(
                    deviceName = lastName,
                    onContinue = { onContinueLastDevice(lastId) },
                )
            }
        }
    }

    if (state.error != null) {
        item(span = { GridItemSpan(2) }) {
            LuminaErrorCard(
                message = state.error,
                onRetry = onRetry,
                onDismiss = onDismissError,
            )
        }
    }
}
