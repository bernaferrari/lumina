package com.lumina.ui.components.session

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionRevision
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import com.lumina.engine.protocol.DesktopCompanionWindow
import com.lumina.ui.res.*
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.text.verbatim
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.abs

internal fun carouselWindows(snapshot: DesktopCompanionSnapshot): List<DesktopCompanionWindow> {
    val active = snapshot.workspaces.firstOrNull { it.active }
    return snapshot.windows.filter { active == null || it.workspaceId == active.id }
        .distinctBy { it.address }
        .sortedWith(compareBy<DesktopCompanionWindow> { it.x ?: Int.MAX_VALUE }.thenBy { it.y ?: Int.MAX_VALUE })
}

internal fun carouselDirection(snapshot: DesktopCompanionSnapshot, enabled: Boolean, right: Boolean): DesktopCompanionAction? {
    if (!enabled || !snapshot.supported || snapshot.windows.none { it.focused }) return null
    val id = "semantic:focus_${if (right) "right" else "left"}"
    return snapshot.shortcuts.firstOrNull { it.id == id }?.let { DesktopCompanionAction("shortcut", it.id) }
}

/** The identity of one user focus intent, independent of later window ordering. */
internal data class CarouselFocusRequest(
    val actionId: String,
    val targetAddress: String,
    val focusedAddressAtRequest: String?,
    val revisionAtRequest: DesktopCompanionRevision?,
) {
    fun action(): DesktopCompanionAction = DesktopCompanionAction(
        type = "focus_window",
        target = targetAddress,
        actionId = actionId,
    ).let { action -> revisionAtRequest?.let(action::scopedTo) ?: action }
}

internal enum class CarouselFocusObservation {
    /** The request is still waiting for a matching host observation. */
    WAITING,

    /** The host now reports the requested window as focused. */
    CONFIRMED,

    /** The host reports a different focus or the action is no longer accepted. */
    REJECTED,

    /** The requested stable identity is no longer present in this carousel. */
    DISAPPEARED,
}

/**
 * Reconcile one request with an authoritative host snapshot.
 *
 * Revisions are ordering evidence, not acknowledgement by themselves: a
 * reorder, geometry update, or unrelated desktop event must not reject a
 * still-live request. A complete revision from a different host generation is
 * rejected because an address can be reused after a compositor restart.
 */
internal fun observeCarouselFocusRequest(
    request: CarouselFocusRequest,
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
): CarouselFocusObservation {
    val currentRevision = snapshot.revisionToken
    val requestedRevision = request.revisionAtRequest
    if (requestedRevision != null && currentRevision != null) {
        // Ignore an out-of-order snapshot from before the action was sent.
        if (currentRevision.generation == requestedRevision.generation &&
            currentRevision.revision < requestedRevision.revision
        ) {
            return CarouselFocusObservation.WAITING
        }
    }

    val target = carouselWindows(snapshot).firstOrNull { it.address == request.targetAddress }
        ?: return CarouselFocusObservation.DISAPPEARED
    if (requestedRevision != null &&
        currentRevision != null &&
        currentRevision.generation != requestedRevision.generation
    ) {
        return CarouselFocusObservation.REJECTED
    }
    if (target.focused) return CarouselFocusObservation.CONFIRMED
    if (!enabled) return CarouselFocusObservation.REJECTED

    // A different focused window is an explicit host-side decision (or a
    // rejection observed through a refreshed snapshot), never an invitation to
    // send the original action again.
    val focusedAddress = snapshot.windows.firstOrNull { it.focused }?.address
    if (focusedAddress != request.focusedAddressAtRequest) {
        return CarouselFocusObservation.REJECTED
    }
    return CarouselFocusObservation.WAITING
}

/** A readable current-window strip. Browsing never crosses a workspace boundary. */
@Composable
internal fun CompanionWindowCarousel(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    invoke: (DesktopCompanionAction) -> Unit,
    unavailableReason: String? = null,
    onOverview: () -> Unit = {},
) {
    val l10nChooseAWindow = stringResource(Res.string.session_choose_a_window)
    val l10nNoWindowsInThis = stringResource(Res.string.session_no_windows_in_this_workspace)
    val localizedChooseAWindow = stringResource(Res.string.ui_choose_a_window_b69776)
    val localizedPreviousWindowInThisWorkspace = stringResource(Res.string.ui_previous_window_in_this_workspace_95f59f)
    val localizedNextWindowInThisWorkspace = stringResource(Res.string.ui_next_window_in_this_workspace_ba7330)

    var order by remember(snapshot.generation) { mutableStateOf(emptyList<String>()) }
    val currentOrder = stableWindowOrder(order, snapshot.windows)
    SideEffect { if (order != currentOrder) order = currentOrder }
    val workspace = snapshot.workspaces.firstOrNull { it.active }?.id ?: snapshot.windows.firstOrNull { it.focused }?.workspaceId
    val windows = currentOrder.mapNotNull { id -> snapshot.windows.firstOrNull { it.address == id && it.workspaceId == workspace } }
    val current = windows.indexOfFirst { it.focused }
    val focused = windows.getOrNull(current)
    val latestSnapshot by rememberUpdatedState(snapshot)
    val latestOrder by rememberUpdatedState(currentOrder)
    val latestEnabled by rememberUpdatedState(enabled)
    val latestInvoke by rememberUpdatedState(invoke)
    Row(Modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(
            onClick = { adjacentWindowAction(latestSnapshot, latestOrder, -1, latestEnabled)?.let(latestInvoke) },
            enabled = adjacentWindowAction(snapshot, currentOrder, -1, enabled) != null,
        ) {
            Icon(com.lumina.ui.components.home.OmarchyHomeIcons.ChevronLeft, localizedPreviousWindowInThisWorkspace)
        }
        Surface(
            onClick = onOverview,
            shape = RoundedCornerShape(2.dp),
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = .04f),
            modifier = Modifier.weight(1f).heightIn(min = 56.dp)
                .pointerInput(snapshot.generation, workspace) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val before = latestSnapshot
                        val beforeOrder = latestOrder
                        var distance = 0f
                        var cancelled = false
                        var dragging = false
                        do {
                            val event = awaitPointerEvent()
                            if (event.changes.count { it.pressed } > 1) cancelled = true
                            val change = event.changes.firstOrNull { it.id == down.id }
                            if (change == null || change.isConsumed) cancelled = true
                            if (change != null) {
                                distance = change.position.x - down.position.x
                                if (kotlin.math.abs(distance) > viewConfiguration.touchSlop && !cancelled) {
                                    dragging = true
                                    change.consume()
                                }
                            }
                        } while (event.changes.any { it.pressed })
                        if (dragging &&
                            !cancelled &&
                            kotlin.math.abs(distance) >= 48.dp.toPx() &&
                            latestEnabled &&
                            latestSnapshot.generation == before.generation
                        ) {
                            adjacentWindowAction(before, beforeOrder, if (distance < 0) 1 else -1, true)?.let { action ->
                                if (latestSnapshot.windows.any { it.address == action.target }) latestInvoke(action)
                            }
                        }
                    }
                }.semantics {
                    contentDescription = localizedChooseAWindow
                    if (!enabled && unavailableReason != null) stateDescription = unavailableReason
                },
        ) {
            Row(
                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        focused?.title?.ifBlank { windowAppName(focused.app) } ?: l10nChooseAWindow,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                    Text(
                        focused?.app?.let(::windowAppName) ?: if (windows.isEmpty()) {
                            l10nNoWindowsInThis
                        } else {
                            pluralStringResource(Res.plurals.sui_palette_window_count, windows.size, windows.size)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
                if (current >= 0) {
                    Text(
                        stringResource(Res.string.sui_position_of_total, current + 1, windows.size),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
        IconButton(
            onClick = { adjacentWindowAction(latestSnapshot, latestOrder, 1, latestEnabled)?.let(latestInvoke) },
            enabled = adjacentWindowAction(snapshot, currentOrder, 1, enabled) != null,
        ) {
            Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Forward, localizedNextWindowInThisWorkspace)
        }
    }
}

internal fun companionQuickAction(snapshot: DesktopCompanionSnapshot, enabled: Boolean, id: String): DesktopCompanionAction? {
    if (!enabled || !snapshot.supported || snapshot.windows.none { it.focused }) return null
    if (id !in setOf("semantic:fullscreen", "semantic:floating")) return null
    return snapshot.shortcuts.firstOrNull { it.id == id }?.let { DesktopCompanionAction("shortcut", it.id) }
}

/** Human-readable labels without leaking reverse-domain IDs into the dock. */
internal fun companionWindowLabel(window: com.lumina.engine.protocol.DesktopCompanionWindow): UiText {
    val app = window.app.trim()
    return when (app.lowercase()) {
        "foot", "footclient", "alacritty", "kitty" -> uiText(Res.string.sui_app_terminal)
        "org.omarchy.agent" -> verbatim("Omarchy")
        "grok-next-alpha" -> verbatim("Grok")
        else -> {
            val label = app.substringAfterLast('.').split('-', '_').filter { it.isNotBlank() }
                .joinToString(" ") { it.replaceFirstChar { char -> char.uppercase() } }
            if (app.endsWith("-Default", ignoreCase = true)) {
                verbatim(window.title.substringAfterLast(" - ").trim().ifBlank { label })
            } else {
                label.takeIf { it.isNotBlank() }?.let(::verbatim) ?: uiText(Res.string.session_application)
            }
        }
    }
}
