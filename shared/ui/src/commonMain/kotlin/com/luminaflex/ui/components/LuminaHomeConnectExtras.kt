package com.luminaflex.ui.components

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.ui.viewmodel.HomeState

/**
 * Saved / pinned hosts — shared between home list and grid layouts.
 */
fun LazyListScope.homeSavedHostsItems(
    isAutoConnecting: Boolean,
    savedHosts: List<RemoteHost>,
    forceOfflineDisplay: Boolean = false,
    hostItem: @Composable (RemoteHost) -> Unit,
) {
    if (isAutoConnecting || savedHosts.isEmpty()) return
    item {
        Text(
            text = "My computers",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
        )
    }
    items(savedHosts, key = { "saved-${it.id}" }) { host ->
        val displayHost = if (forceOfflineDisplay) host.copy(online = false) else host
        hostItem(displayHost)
    }
}

fun LazyGridScope.homeSavedHostsItems(
    isAutoConnecting: Boolean,
    savedHosts: List<RemoteHost>,
    forceOfflineDisplay: Boolean = false,
    hostItem: @Composable (RemoteHost) -> Unit,
) {
    if (isAutoConnecting || savedHosts.isEmpty()) return
    item(span = { GridItemSpan(2) }) {
        Text(
            text = "My computers",
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
        )
    }
    items(savedHosts, key = { "saved-${it.id}" }) { host ->
        val displayHost = if (forceOfflineDisplay) host.copy(online = false) else host
        hostItem(displayHost)
    }
}

/**
 * Relay-first and fallback connect options — shown after device lists (CRD-style:
 * my computers first, then "connect with a code").
 */
fun LazyListScope.homeFooterConnectItems(
    state: HomeState,
    onTailscale: () -> Unit,
    onManualConnect: (String) -> Unit,
    onRelayConnect: (String, String) -> Unit,
    onSupportCodeConnect: (String) -> Unit = {},
    onConfigureRelayUrl: ((String) -> Unit)? = null,
    relayUrlDraft: String = "",
    onRelayUrlDraftChange: ((String) -> Unit)? = null,
    onApplyRelayUrl: (() -> Unit)? = null,
) {
    if (state.isAutoConnecting) return

    val relayConfigured = !state.relayUrl.isNullOrBlank()
    val noDevices =
        state.hosts.isEmpty() &&
            state.savedHosts.isEmpty() &&
            state.vncMachines.isEmpty() &&
            state.rdpMachines.isEmpty() &&
            !state.isDiscovering


    if (!relayConfigured && onConfigureRelayUrl != null && onRelayUrlDraftChange != null && onApplyRelayUrl != null) {
        item {
            HomeFooterRelayUrlCard(
                relayUrlDraft = relayUrlDraft,
                onRelayUrlDraftChange = onRelayUrlDraftChange,
                onApply = onApplyRelayUrl,
            )
        }
    }

    if (relayConfigured) {
        item {
            HomeFooterRelayConnectCard(state = state, onRelayConnect = onRelayConnect)
        }
        item {
            LuminaSupportCodeConnectCard(onConnect = onSupportCodeConnect)
        }
    }

    item {
        HomeFooterMoreConnectSection(
            state = state,
            noDevices = noDevices,
            relayConfigured = relayConfigured,
            onTailscale = onTailscale,
            onManualConnect = onManualConnect,
            onRelayConnect = onRelayConnect,
        )
    }
}

fun LazyGridScope.homeFooterConnectItems(
    state: HomeState,
    onTailscale: () -> Unit,
    onManualConnect: (String) -> Unit,
    onRelayConnect: (String, String) -> Unit,
    onSupportCodeConnect: (String) -> Unit = {},
    onConfigureRelayUrl: ((String) -> Unit)? = null,
    relayUrlDraft: String = "",
    onRelayUrlDraftChange: ((String) -> Unit)? = null,
    onApplyRelayUrl: (() -> Unit)? = null,
) {
    if (state.isAutoConnecting) return

    val relayConfigured = !state.relayUrl.isNullOrBlank()
    val noDevices =
        state.hosts.isEmpty() &&
            state.savedHosts.isEmpty() &&
            state.vncMachines.isEmpty() &&
            state.rdpMachines.isEmpty() &&
            !state.isDiscovering


    if (!relayConfigured && onConfigureRelayUrl != null && onRelayUrlDraftChange != null && onApplyRelayUrl != null) {
        item {
            HomeFooterRelayUrlCard(
                relayUrlDraft = relayUrlDraft,
                onRelayUrlDraftChange = onRelayUrlDraftChange,
                onApply = onApplyRelayUrl,
            )
        }
    }

    if (relayConfigured) {
        item(span = { GridItemSpan(2) }) {
            HomeFooterRelayConnectCard(state = state, onRelayConnect = onRelayConnect)
        }
        item(span = { GridItemSpan(2) }) {
            LuminaSupportCodeConnectCard(onConnect = onSupportCodeConnect)
        }
    }

    item(span = { GridItemSpan(2) }) {
        HomeFooterMoreConnectSection(
            state = state,
            noDevices = noDevices,
            relayConfigured = relayConfigured,
            onTailscale = onTailscale,
            onManualConnect = onManualConnect,
            onRelayConnect = onRelayConnect,
        )
    }
}

@Composable
private fun HomeFooterRelayUrlCard(
    relayUrlDraft: String,
    onRelayUrlDraftChange: (String) -> Unit,
    onApply: () -> Unit,
) {
    LuminaRelayUrlCard(
        relayUrlDraft = relayUrlDraft,
        onRelayUrlDraftChange = onRelayUrlDraftChange,
        onApply = onApply,
        modifier = Modifier.padding(top = 8.dp),
    )
}

@Composable
private fun HomeFooterRelayConnectCard(
    state: HomeState,
    onRelayConnect: (String, String) -> Unit,
) {
    LuminaRelayConnectCard(
        isHosting = com.luminaflex.ui.platform.supportsHostMode,
        myDeviceId = state.relayDeviceId,
        myDevicePassword = state.relayDevicePassword,
        onConnect = onRelayConnect,
        modifier = Modifier.padding(top = 8.dp),
    )
}

@Composable
private fun HomeFooterMoreConnectSection(
    state: HomeState,
    noDevices: Boolean,
    relayConfigured: Boolean,
    onTailscale: () -> Unit,
    onManualConnect: (String) -> Unit,
    onRelayConnect: (String, String) -> Unit,
) {
    LuminaMoreConnectSection(
        expandedByDefault = noDevices && !relayConfigured,
        tailscaleActive = state.tailscaleActive,
        onConnectFromAnywhere = onTailscale,
        onManualConnect = onManualConnect,
        showRelay = relayConfigured,
        relayIsHosting = com.luminaflex.ui.platform.supportsHostMode,
        relayDeviceId = state.relayDeviceId,
        relayDevicePassword = state.relayDevicePassword,
        onRelayConnect = onRelayConnect,
        showRelayInSection = !relayConfigured,
    )
}