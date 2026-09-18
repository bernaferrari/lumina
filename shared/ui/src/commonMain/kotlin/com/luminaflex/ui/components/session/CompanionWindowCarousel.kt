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
import com.luminaflex.engine.protocol.DesktopCompanionSnapshot
import com.luminaflex.engine.protocol.DesktopCompanionWindow
import kotlinx.coroutines.delay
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

internal fun confirmedCarouselRequest(
    requestedAddress: String?,
    requestedRevision: Long?,
    snapshotRevision: Long,
    focusedAddress: String?,
): String? = requestedAddress?.takeUnless { address ->
    address == focusedAddress ||
        (requestedRevision != null && snapshotRevision > requestedRevision)
}

internal const val carouselRequestFallbackDelayMillis = 2_000L

internal fun shouldExpireCarouselRequest(
    currentAddress: String?,
    currentRevision: Long?,
    requestAddress: String?,
    requestRevision: Long?,
    elapsedMillis: Long,
    timeoutMillis: Long = carouselRequestFallbackDelayMillis,
): Boolean = currentAddress != null &&
    currentAddress == requestAddress &&
    currentRevision == requestRevision &&
    elapsedMillis >= timeoutMillis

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
            val latestSnapshotRevision by rememberUpdatedState(snapshot.revision)
            var requestedAddress by remember { mutableStateOf<String?>(null) }
            var requestedRevision by remember { mutableStateOf<Long?>(null) }
            var userScroll by remember { mutableStateOf(false) }
            val focusedAddress = windows.firstOrNull { it.focused }?.address
            LaunchedEffect(requestedAddress, requestedRevision) {
                val requestAddress = requestedAddress ?: return@LaunchedEffect
                val requestRevision = requestedRevision
                delay(carouselRequestFallbackDelayMillis)
                if (shouldExpireCarouselRequest(
                        currentAddress = requestedAddress,
                        currentRevision = requestedRevision,
                        requestAddress = requestAddress,
                        requestRevision = requestRevision,
                        elapsedMillis = carouselRequestFallbackDelayMillis,
                    )
                ) {
                    requestedAddress = null
                    requestedRevision = null
                }
            }
            // Geometry changes must not retarget a gesture or trigger a second snap.
            // Wait for a real host focus change (or request timeout), then follow it.
            LaunchedEffect(
                focusedAddress,
                snapshot.revision,
                requestedAddress,
                requestedRevision,
                windows.map { it.address },
            ) {
                val remaining = confirmedCarouselRequest(
                    requestedAddress = requestedAddress,
                    requestedRevision = requestedRevision,
                    snapshotRevision = snapshot.revision,
                    focusedAddress = focusedAddress,
                )
                if (remaining == null) {
                    requestedAddress = null
                    requestedRevision = null
                }
                if (requestedAddress == null) {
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
                            if (latestEnabled && !window.focused) {
                                requestedAddress = window.address
                                requestedRevision = latestSnapshotRevision.takeIf { it > 0L }
                                latestInvoke(DesktopCompanionAction("focus_window", window.address))
                            }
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
                    val centered = window.address == (requestedAddress ?: focusedAddress)
                    Surface(
                        onClick = {
                            if (!window.focused) {
                                requestedAddress = window.address
                                requestedRevision = latestSnapshotRevision.takeIf { it > 0L }
                                invoke(DesktopCompanionAction("focus_window", window.address))
                            }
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
