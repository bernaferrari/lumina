package com.luminaflex.ui.components.home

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
import com.luminaflex.domain.model.Platform
import com.luminaflex.domain.model.RdpMachine
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.domain.model.TransportPreference
import com.luminaflex.domain.model.VncMachine
import com.luminaflex.ui.components.LuminaHostPreviewCard
import com.luminaflex.ui.preview.HostPreviewStore
import com.luminaflex.ui.res.*
import com.luminaflex.ui.viewmodel.connectivityPathLabel
import com.luminaflex.ui.viewmodel.friendlyPlatformLabel
import org.jetbrains.compose.resources.stringResource

/**
 * Device cards: saved hosts, nearby hosts, VNC computers, and Windows PCs.
 * Extracted from [com.luminaflex.ui.screens.HomeScreen].
 */

@Composable
internal fun HostPreviewItem(
    host: RemoteHost,
    previewStore: HostPreviewStore,
    onConnect: () -> Unit,
    onOpenCompanion: (() -> Unit)? = null,
    saved: Boolean = false,
    onRename: (() -> Unit)? = null,
    onRemove: (() -> Unit)? = null,
    onSetTransport: ((TransportPreference) -> Unit)? = null,
    online: Boolean? = null,
) {
    LuminaHostPreviewCard(
        hostId = host.id,
        displayName = host.displayName,
        statusLine = friendlyHostStatus(host),
        pathLabel = connectivityPathLabel(host.path),
        platform = host.platform,
        previewStore = previewStore,
        onConnect = onConnect,
        onOpenCompanion = onOpenCompanion,
        onRename = onRename,
        onRemove = onRemove,
        onSetTransport = onSetTransport,
        online = online,
    )
}

@Composable
internal fun HomeSavedHostPreviewItem(
    host: RemoteHost,
    previewStore: HostPreviewStore,
    onConnect: () -> Unit,
    onOpenCompanion: (() -> Unit)? = null,
    onRename: () -> Unit,
    onRemove: () -> Unit,
    onSetTransport: (TransportPreference) -> Unit,
    online: Boolean? = null,
) {
    HostPreviewItem(
        host = host,
        previewStore = previewStore,
        onConnect = onConnect,
        onOpenCompanion = onOpenCompanion,
        saved = true,
        onRename = onRename,
        onRemove = onRemove,
        onSetTransport = onSetTransport,
        online = online,
    )
}

internal fun friendlyHostStatus(host: RemoteHost): String {
    val platform = friendlyPlatformLabel(host.platform)
    return if (host.online) {
        "$platform · Available now"
    } else {
        val lastSeen = formatLastSeenLabel(host.lastSeen)
        if (lastSeen != null) "$platform · Last seen $lastSeen" else platform
    }
}

internal fun formatLastSeenLabel(lastSeen: String?): String? {
    if (lastSeen.isNullOrBlank()) return null
    val instant = runCatching { kotlin.time.Instant.parse(lastSeen) }.getOrNull() ?: return null
    val elapsedMs =
        kotlin.time.Clock.System
            .now()
            .toEpochMilliseconds() - instant.toEpochMilliseconds()
    return when {
        elapsedMs < 60_000 -> "just now"
        elapsedMs < 3_600_000 -> "${elapsedMs / 60_000}m ago"
        elapsedMs < 86_400_000 -> "${elapsedMs / 3_600_000}h ago"
        elapsedMs < 604_800_000 -> "${elapsedMs / 86_400_000}d ago"
        else -> "${elapsedMs / 604_800_000}w ago"
    }
}

internal fun LazyListScope.vncMachineListItems(
    machines: List<VncMachine>,
    previewStore: HostPreviewStore,
    onConnect: (VncMachine) -> Unit,
    onWake: (VncMachine) -> Unit,
    onEdit: (VncMachine) -> Unit,
    onRemove: (VncMachine) -> Unit,
) {
    if (machines.isEmpty()) return
    item {
        Text(
            text = stringResource(Res.string.home_vnc_computers),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
        )
    }
    items(machines, key = { "vnc-${it.id}" }) { machine ->
        VncMachinePreviewItem(
            machine = machine,
            previewStore = previewStore,
            onConnect = { onConnect(machine) },
            onWake = machine.wakeMacAddress?.let { { onWake(machine) } },
            onEdit = { onEdit(machine) },
            onRemove = { onRemove(machine) },
        )
    }
}

internal fun LazyGridScope.vncMachineGridItems(
    machines: List<VncMachine>,
    previewStore: HostPreviewStore,
    onConnect: (VncMachine) -> Unit,
    onWake: (VncMachine) -> Unit,
    onEdit: (VncMachine) -> Unit,
    onRemove: (VncMachine) -> Unit,
) {
    if (machines.isEmpty()) return
    item(span = { GridItemSpan(2) }) {
        Text(
            text = stringResource(Res.string.home_vnc_computers),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
        )
    }
    items(machines, key = { "vnc-${it.id}" }) { machine ->
        VncMachinePreviewItem(
            machine = machine,
            previewStore = previewStore,
            onConnect = { onConnect(machine) },
            onWake = machine.wakeMacAddress?.let { { onWake(machine) } },
            onEdit = { onEdit(machine) },
            onRemove = { onRemove(machine) },
        )
    }
}

@Composable
private fun VncMachinePreviewItem(
    machine: VncMachine,
    previewStore: HostPreviewStore,
    onConnect: () -> Unit,
    onWake: (() -> Unit)? = null,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
) {
    val status =
        buildString {
            append("VNC · ${machine.host}:${machine.port}")
            if (machine.useTls) append(" · TLS")
            if (machine.sshTunnel != null) append(" · SSH")
        }
    LuminaHostPreviewCard(
        hostId = machine.hostEndpointId(),
        displayName = machine.name,
        statusLine = status,
        pathLabel = "Saved",
        platform = Platform.MACOS,
        previewStore = previewStore,
        onConnect = onConnect,
        onWake = onWake,
        onRename = onEdit,
        editLabel = "Edit connection",
        onRemove = onRemove,
    )
}

internal fun LazyListScope.rdpMachineListItems(
    machines: List<RdpMachine>,
    previewStore: HostPreviewStore,
    onConnect: (RdpMachine) -> Unit,
    onWake: (RdpMachine) -> Unit,
    onEdit: (RdpMachine) -> Unit,
    onRemove: (RdpMachine) -> Unit,
) {
    if (machines.isEmpty()) return
    item {
        Text(
            text = stringResource(Res.string.home_windows_pcs),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
        )
    }
    items(machines, key = { "rdp-${it.id}" }) { machine ->
        RdpMachinePreviewItem(
            machine = machine,
            previewStore = previewStore,
            onConnect = { onConnect(machine) },
            onWake = machine.wakeMacAddress?.let { { onWake(machine) } },
            onEdit = { onEdit(machine) },
            onRemove = { onRemove(machine) },
        )
    }
}

internal fun LazyGridScope.rdpMachineGridItems(
    machines: List<RdpMachine>,
    previewStore: HostPreviewStore,
    onConnect: (RdpMachine) -> Unit,
    onWake: (RdpMachine) -> Unit,
    onEdit: (RdpMachine) -> Unit,
    onRemove: (RdpMachine) -> Unit,
) {
    if (machines.isEmpty()) return
    item(span = { GridItemSpan(2) }) {
        Text(
            text = stringResource(Res.string.home_windows_pcs),
            style = MaterialTheme.typography.titleLarge,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.padding(top = 4.dp, bottom = 4.dp),
        )
    }
    items(machines, key = { "rdp-${it.id}" }) { machine ->
        RdpMachinePreviewItem(
            machine = machine,
            previewStore = previewStore,
            onConnect = { onConnect(machine) },
            onWake = machine.wakeMacAddress?.let { { onWake(machine) } },
            onEdit = { onEdit(machine) },
            onRemove = { onRemove(machine) },
        )
    }
}

@Composable
private fun RdpMachinePreviewItem(
    machine: RdpMachine,
    previewStore: HostPreviewStore,
    onConnect: () -> Unit,
    onWake: (() -> Unit)? = null,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
) {
    val status =
        buildString {
            append("RDP · ${machine.host}:${machine.port}")
            if (!machine.domain.isNullOrBlank()) append(" · ${machine.domain}")
        }
    LuminaHostPreviewCard(
        hostId = machine.hostEndpointId(),
        displayName = machine.name,
        statusLine = status,
        pathLabel = "Saved",
        platform = Platform.WINDOWS,
        previewStore = previewStore,
        onConnect = onConnect,
        onWake = onWake,
        onRename = onEdit,
        editLabel = "Edit connection",
        onRemove = onRemove,
    )
}
