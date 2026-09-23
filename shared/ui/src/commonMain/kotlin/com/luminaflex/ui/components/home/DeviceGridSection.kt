package com.luminaflex.ui.components.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.luminaflex.domain.model.AuthenticatedReachability
import com.luminaflex.domain.model.HostOnlineStatus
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
import org.jetbrains.compose.resources.StringResource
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
    reachability: HostOnlineStatus? = null,
    online: Boolean? = null,
) {
    val effectiveOnline = online ?: reachability?.online ?: when (host.presence.authenticatedReachability) {
        AuthenticatedReachability.REACHABLE -> true
        AuthenticatedReachability.OFFLINE -> false
        AuthenticatedReachability.UNKNOWN -> null
    }
    LuminaHostPreviewCard(
        hostId = host.id,
        displayName = host.displayName,
        statusLine = friendlyHostStatus(host, reachability),
        pathLabel = connectivityPathLabel(host.path),
        platform = host.platform,
        previewStore = previewStore,
        onConnect = onConnect,
        onOpenCompanion = onOpenCompanion,
        onRename = onRename,
        onRemove = onRemove,
        onSetTransport = onSetTransport,
        online = effectiveOnline,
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
    reachability: HostOnlineStatus? = null,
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
        reachability = reachability,
        online = online,
    )
}

@Composable
internal fun friendlyHostStatus(host: RemoteHost, reachability: HostOnlineStatus? = null): String {
    val platform = friendlyPlatformLabel(host.platform)
    val authenticatedReachability = when {
        reachability?.online == true -> AuthenticatedReachability.REACHABLE
        reachability != null -> AuthenticatedReachability.OFFLINE
        else -> host.presence.authenticatedReachability
    }
    return if (authenticatedReachability == AuthenticatedReachability.REACHABLE || host.online) {
        "$platform · ${stringResource(Res.string.home_status_available)}"
    } else {
        val lastSeenEpochMs =
            reachability?.lastSeenEpochMs
                ?: host.presence.lastVerifiedEpochMs
                ?: parseLastSeenEpochMs(host.lastSeen)
        val lastSeen = lastSeenEpochMs?.let { localizedLastSeenLabel(it) }
        if (lastSeen != null) {
            "$platform · ${stringResource(Res.string.home_status_last_seen, lastSeen)}"
        } else if (authenticatedReachability == AuthenticatedReachability.OFFLINE) {
            "$platform · ${stringResource(Res.string.home_status_offline)}"
        } else {
            platform
        }
    }
}

private fun parseLastSeenEpochMs(lastSeen: String?): Long? {
    if (lastSeen.isNullOrBlank()) return null
    return runCatching { kotlin.time.Instant.parse(lastSeen).toEpochMilliseconds() }.getOrNull()
}

@Composable
private fun localizedLastSeenLabel(lastSeenEpochMs: Long): String {
    val elapsedMs =
        (kotlin.time.Clock.System.now().toEpochMilliseconds() - lastSeenEpochMs)
            .coerceAtLeast(0)
    return when (val relative = relativeTime(elapsedMs)) {
        RelativeTime.JustNow -> stringResource(Res.string.home_status_just_now)
        is RelativeTime.Counted -> stringResource(relative.resource, relative.count)
    }
}

internal fun formatLastSeenLabel(lastSeenEpochMs: Long, nowEpochMs: Long): String {
    val elapsedMs = (nowEpochMs - lastSeenEpochMs).coerceAtLeast(0)
    return formatRelativeTimeForTest(elapsedMs)
}

internal fun formatLastSeenLabel(lastSeen: String?): String? = parseLastSeenEpochMs(lastSeen)?.let {
    formatLastSeenLabel(it, kotlin.time.Clock.System.now().toEpochMilliseconds())
}

private sealed interface RelativeTime {
    data object JustNow : RelativeTime

    data class Counted(val resource: StringResource, val count: Long) : RelativeTime
}

private fun relativeTime(elapsedMs: Long): RelativeTime = when {
    elapsedMs < 60_000 -> RelativeTime.JustNow
    elapsedMs < 3_600_000 -> RelativeTime.Counted(Res.string.home_status_minutes, elapsedMs / 60_000)
    elapsedMs < 86_400_000 -> RelativeTime.Counted(Res.string.home_status_hours, elapsedMs / 3_600_000)
    elapsedMs < 604_800_000 -> RelativeTime.Counted(Res.string.home_status_days, elapsedMs / 86_400_000)
    else -> RelativeTime.Counted(Res.string.home_status_weeks, elapsedMs / 604_800_000)
}

private fun formatRelativeTimeForTest(elapsedMs: Long): String = when (val relative = relativeTime(elapsedMs)) {
    RelativeTime.JustNow -> "just now"
    is RelativeTime.Counted -> when (relative.resource) {
        Res.string.home_status_minutes -> "${relative.count}m ago"
        Res.string.home_status_hours -> "${relative.count}h ago"
        Res.string.home_status_days -> "${relative.count}d ago"
        Res.string.home_status_weeks -> "${relative.count}w ago"
        else -> error("unexpected relative time resource")
    }
}

internal fun LazyListScope.vncMachineListItems(
    machines: List<VncMachine>,
    previewStore: HostPreviewStore,
    onConnect: (VncMachine) -> Unit,
    onWake: (VncMachine) -> Unit,
    onEdit: (VncMachine) -> Unit,
    onRemove: (VncMachine) -> Unit,
    desktopLayout: Boolean = false,
) {
    if (machines.isEmpty()) return
    if (desktopLayout) {
        item(key = "vnc-connection-group") {
            DesktopConnectionGroup(stringResource(Res.string.home_vnc_computers)) {
                machines.forEachIndexed { index, machine ->
                    if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.58f))
                    VncMachineRow(
                        machine = machine,
                        onConnect = { onConnect(machine) },
                        onWake = machine.wakeMacAddress?.let { { onWake(machine) } },
                        onEdit = { onEdit(machine) },
                        onRemove = { onRemove(machine) },
                        desktopLayout = true,
                        groupedDesktopRow = true,
                    )
                }
            }
        }
        return
    }
    if (!desktopLayout) {
        item {
            Text(
                text = stringResource(Res.string.home_vnc_computers),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 20.dp, bottom = 10.dp),
            )
        }
    }
    items(machines, key = { "vnc-${it.id}" }) { machine ->
        VncMachineRow(
            machine = machine,
            onConnect = { onConnect(machine) },
            onWake = machine.wakeMacAddress?.let { { onWake(machine) } },
            onEdit = { onEdit(machine) },
            onRemove = { onRemove(machine) },
            desktopLayout = desktopLayout,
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
    desktopLayout: Boolean = false,
) {
    if (machines.isEmpty()) return
    if (desktopLayout) {
        item(key = "rdp-connection-group") {
            DesktopConnectionGroup(stringResource(Res.string.home_windows_pcs)) {
                machines.forEachIndexed { index, machine ->
                    if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.58f))
                    RdpMachineRow(
                        machine = machine,
                        onConnect = { onConnect(machine) },
                        onWake = machine.wakeMacAddress?.let { { onWake(machine) } },
                        onEdit = { onEdit(machine) },
                        onRemove = { onRemove(machine) },
                        desktopLayout = true,
                        groupedDesktopRow = true,
                    )
                }
            }
        }
        return
    }
    if (!desktopLayout) {
        item {
            Text(
                text = stringResource(Res.string.home_windows_pcs),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 20.dp, bottom = 10.dp),
            )
        }
    }
    items(machines, key = { "rdp-${it.id}" }) { machine ->
        RdpMachineRow(
            machine = machine,
            onConnect = { onConnect(machine) },
            onWake = machine.wakeMacAddress?.let { { onWake(machine) } },
            onEdit = { onEdit(machine) },
            onRemove = { onRemove(machine) },
            desktopLayout = desktopLayout,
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

@Composable
internal fun VncMachineRow(
    machine: VncMachine,
    onConnect: () -> Unit,
    onWake: (() -> Unit)?,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
    desktopLayout: Boolean,
    groupedDesktopRow: Boolean = false,
) {
    ComputerConnectionRow(
        title = machine.name,
        subtitle = buildString {
            append("VNC · ")
            append(machine.hostEndpointId().removePrefix("vnc://"))
            if (machine.useTls) append(" · TLS")
            if (machine.sshTunnel != null) append(" · SSH")
        },
        onConnect = onConnect,
        onWake = onWake,
        onEdit = onEdit,
        onRemove = onRemove,
        desktopLayout = desktopLayout,
        groupedDesktopRow = groupedDesktopRow,
    )
}

@Composable
internal fun RdpMachineRow(
    machine: RdpMachine,
    onConnect: () -> Unit,
    onWake: (() -> Unit)?,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
    desktopLayout: Boolean,
    groupedDesktopRow: Boolean = false,
) {
    ComputerConnectionRow(
        title = machine.name,
        subtitle = "RDP · ${machine.hostEndpointId().removePrefix("rdp://")}",
        onConnect = onConnect,
        onWake = onWake,
        onEdit = onEdit,
        onRemove = onRemove,
        desktopLayout = desktopLayout,
        groupedDesktopRow = groupedDesktopRow,
    )
}

@Composable
private fun DesktopConnectionGroup(label: String, rows: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            text = label.uppercase(),
            style = MaterialTheme.typography.labelSmall.copy(
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                fontSize = 10.sp,
                letterSpacing = 0.7.sp,
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 21.dp, bottom = 9.dp),
        )
        Column(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(4.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.42f))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.72f), RoundedCornerShape(4.dp)),
            content = rows,
        )
    }
}
