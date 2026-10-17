package com.lumina.ui.components.home

import androidx.compose.runtime.Composable
import com.lumina.domain.model.RdpMachine
import com.lumina.domain.model.VncMachine
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/** VNC and Windows computers in the home list, plus relative "last seen" labels. */

@Composable
internal fun VncMachineRow(
    machine: VncMachine,
    onConnect: () -> Unit,
    onWake: (() -> Unit)?,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
    desktopLayout: Boolean,
) {
    val l10nVnc = stringResource(Res.string.home_vnc)
    ComputerConnectionRow(
        title = machine.name,
        badge = l10nVnc,
        subtitle = buildString {
            append(machine.hostEndpointId().removePrefix("vnc://"))
            if (machine.useTls) append(" · TLS")
            if (machine.sshTunnel != null) append(" · SSH")
        },
        onConnect = onConnect,
        onWake = onWake,
        onEdit = onEdit,
        onRemove = onRemove,
        desktopLayout = desktopLayout,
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
) {
    val l10nRdp = stringResource(Res.string.home_rdp)
    ComputerConnectionRow(
        title = machine.name,
        badge = l10nRdp,
        subtitle = machine.hostEndpointId().removePrefix("rdp://"),
        onConnect = onConnect,
        onWake = onWake,
        onEdit = onEdit,
        onRemove = onRemove,
        desktopLayout = desktopLayout,
    )
}

private fun parseLastSeenEpochMs(lastSeen: String?): Long? {
    if (lastSeen.isNullOrBlank()) return null
    return runCatching { kotlin.time.Instant.parse(lastSeen).toEpochMilliseconds() }.getOrNull()
}

@Composable
internal fun localizedLastSeenLabel(lastSeenEpochMs: Long): String {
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
