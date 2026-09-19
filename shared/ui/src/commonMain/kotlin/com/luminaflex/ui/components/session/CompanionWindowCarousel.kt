package com.luminaflex.ui.components.session

import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import com.luminaflex.engine.protocol.DesktopCompanionAction
import com.luminaflex.engine.protocol.DesktopCompanionRevision
import com.luminaflex.engine.protocol.DesktopCompanionSnapshot
import com.luminaflex.engine.protocol.DesktopCompanionWindow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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

/** Square window tiles; a user fling focuses once, host updates never echo input. */
@Composable
internal fun CompanionWindowCarousel(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    invoke: (DesktopCompanionAction) -> Unit,
    unavailableReason: String? = null,
) {
    val windows = carouselWindows(snapshot)
    if (windows.isEmpty()) {
        Box(Modifier.fillMaxWidth().height(72.dp), contentAlignment = Alignment.Center) {
            Text("No open windows", style = MaterialTheme.typography.bodySmall)
        }
        return
    }
    val focusedPage = windows.indexOfFirst { it.focused }.coerceAtLeast(0)
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().height(76.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(
            onClick = { carouselDirection(snapshot, enabled, false)?.let(invoke) },
            enabled = carouselDirection(snapshot, enabled, false) != null,
            modifier = Modifier.semantics {
                if (carouselDirection(snapshot, enabled, false) == null && unavailableReason != null) {
                    stateDescription = "Unavailable: $unavailableReason"
                }
            },
        ) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, "Focus window left")
        }
        key(snapshot.workspaces.firstOrNull { it.active }?.id) {
            val pager = rememberPagerState(initialPage = focusedPage, pageCount = { windows.size })
            val scope = rememberCoroutineScope()
            val dragging by pager.interactionSource.collectIsDraggedAsState()
            val latestWindows by rememberUpdatedState(windows)
            val latestEnabled by rememberUpdatedState(enabled)
            val latestInvoke by rememberUpdatedState(invoke)
            val latestSnapshot by rememberUpdatedState(snapshot)
            var requestSequence by remember { mutableStateOf(0L) }
            var pendingRequest by remember { mutableStateOf<CarouselFocusRequest?>(null) }
            var userScroll by remember { mutableStateOf(false) }
            val confirmedFocusedAddress = windows.firstOrNull { it.focused }?.address

            fun beginFocusRequest(address: String) {
                if (!latestEnabled) return
                if (pendingRequest?.targetAddress == address) return
                requestSequence += 1L
                val request = CarouselFocusRequest(
                    actionId = "carousel-focus-$requestSequence",
                    targetAddress = address,
                    focusedAddressAtRequest = latestSnapshot.windows.firstOrNull { it.focused }?.address,
                    revisionAtRequest = latestSnapshot.revisionToken,
                )
                pendingRequest = request
                latestInvoke(request.action())
            }

            // Geometry changes must not retarget a gesture or trigger a second snap.
            // Wait for a matching host observation, rejection, or disappearance,
            // then follow the host's confirmed focus.
            LaunchedEffect(
                confirmedFocusedAddress,
                snapshot.revision,
                snapshot.generation,
                enabled,
                pendingRequest?.actionId,
                windows.map { it.address },
            ) {
                val request = pendingRequest
                val observation = request?.let { observeCarouselFocusRequest(it, snapshot, enabled) }
                if (request != null && observation != CarouselFocusObservation.WAITING) {
                    // Match by action identity so an old effect cannot clear a
                    // newer gesture aimed at another window.
                    if (pendingRequest?.actionId == request.actionId) pendingRequest = null
                }
                if (request == null || observation != CarouselFocusObservation.WAITING) {
                    snapshotFlow { !pager.isScrollInProgress && !userScroll }.first { it }
                    val target = latestWindows.indexOfFirst { it.focused }.coerceAtLeast(0)
                    if (pager.currentPage != target || abs(pager.currentPageOffsetFraction) > .02f) {
                        pager.animateScrollToPage(target)
                    }
                }
            }
            LaunchedEffect(pager) {
                snapshotFlow { Triple(dragging, pager.isScrollInProgress, pager.settledPage) }.collect { (dragged, scrolling, page) ->
                    if (dragged) userScroll = true
                    if (!dragged && !scrolling && userScroll) {
                        userScroll = false
                        latestWindows.getOrNull(page)?.let { window ->
                            if (!window.focused) beginFocusRequest(window.address)
                        }
                    }
                }
            }
            BoxWithConstraints(Modifier.weight(1f)) {
                HorizontalPager(
                    state = pager,
                    pageSize = PageSize.Fixed(56.dp),
                    contentPadding = PaddingValues(horizontal = ((maxWidth - 56.dp) / 2).coerceAtLeast(0.dp)),
                    pageSpacing = 10.dp,
                    userScrollEnabled = enabled,
                    flingBehavior = PagerDefaults.flingBehavior(pager, pagerSnapDistance = PagerSnapDistance.atMost(5)),
                    key = { windows[it].address },
                    modifier = Modifier.fillMaxWidth().height(64.dp),
                ) { page ->
                    val window = windows[page]
                    val centered = window.address == (pendingRequest?.targetAddress ?: confirmedFocusedAddress)
                    Surface(
                        onClick = {
                            if (!window.focused) beginFocusRequest(window.address)
                            scope.launch { pager.animateScrollToPage(page) }
                        },
                        enabled = enabled,
                        shape = RoundedCornerShape(10.dp),
                        color = if (centered) colors.primary.copy(alpha = .12f) else androidx.compose.ui.graphics.Color.Transparent,
                        modifier = Modifier.size(56.dp).graphicsLayer {
                            val proximity = (1f - abs(pager.currentPage - page + pager.currentPageOffsetFraction)).coerceIn(0f, 1f)
                            scaleX = .88f + .12f * proximity
                            scaleY = scaleX
                            alpha = .65f + .35f * proximity
                        }.drawWithContent {
                            drawContent()
                            if (centered) {
                                drawRoundRect(
                                    colors.primary,
                                    Offset((size.width - 18.dp.toPx()) / 2f, size.height - 3.dp.toPx()),
                                    Size(18.dp.toPx(), 2.dp.toPx()),
                                    CornerRadius(1.dp.toPx()),
                                )
                            }
                        }.semantics {
                            contentDescription = "${companionWindowLabel(window)}: ${window.title}"
                            selected = window.focused
                            stateDescription = when {
                                window.focused -> "Focused window"
                                !enabled && unavailableReason != null -> "Unavailable: $unavailableReason"
                                else -> "Tap to focus"
                            }
                        },
                    ) {
                        Box(Modifier.padding(12.dp), contentAlignment = Alignment.Center) {
                            if (window.icon != null) {
                                WindowStoryIcon(window, Modifier.size(28.dp))
                            } else {
                                Text(
                                    companionWindowLabel(window).take(1),
                                    style = MaterialTheme.typography.titleLarge,
                                    color = colors.onSurface,
                                )
                            }
                        }
                    }
                }
            }
        }
        IconButton(
            onClick = { carouselDirection(snapshot, enabled, true)?.let(invoke) },
            enabled = carouselDirection(snapshot, enabled, true) != null,
            modifier = Modifier.semantics {
                if (carouselDirection(snapshot, enabled, true) == null && unavailableReason != null) {
                    stateDescription = "Unavailable: $unavailableReason"
                }
            },
        ) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "Focus window right")
        }
    }
}

internal fun companionQuickAction(snapshot: DesktopCompanionSnapshot, enabled: Boolean, id: String): DesktopCompanionAction? {
    if (!enabled || !snapshot.supported || snapshot.windows.none { it.focused }) return null
    if (id !in setOf("semantic:fullscreen", "semantic:floating")) return null
    return snapshot.shortcuts.firstOrNull { it.id == id }?.let { DesktopCompanionAction("shortcut", it.id) }
}

/** Human-readable labels without leaking reverse-domain IDs into the dock. */
internal fun companionWindowLabel(window: com.luminaflex.engine.protocol.DesktopCompanionWindow): String {
    val app = window.app.trim()
    return when (app.lowercase()) {
        "foot", "footclient", "alacritty", "kitty" -> "Terminal"
        "org.omarchy.agent" -> "Omarchy"
        "grok-next-alpha" -> "Grok"
        else -> {
            val label = app.substringAfterLast('.').split('-', '_').filter { it.isNotBlank() }
                .joinToString(" ") { it.replaceFirstChar { char -> char.uppercase() } }
            if (app.endsWith("-Default", ignoreCase = true)) {
                window.title.substringAfterLast(" - ").trim().ifBlank { label }
            } else {
                label.ifBlank { "Application" }
            }
        }
    }
}
