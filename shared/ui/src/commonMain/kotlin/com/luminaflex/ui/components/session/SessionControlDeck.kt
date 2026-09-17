package com.luminaflex.ui.components.session

import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.automirrored.rounded.Launch
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.luminaflex.engine.protocol.DesktopCompanionAction
import com.luminaflex.engine.protocol.DesktopCompanionSnapshot
import com.luminaflex.engine.protocol.DesktopCompanionTheme
import com.luminaflex.engine.protocol.DesktopCompanionWindow
import com.luminaflex.engine.protocol.DesktopCompanionWorkspace
import kotlinx.coroutines.delay
import kotlin.math.max
import kotlin.math.pow

/**
 * Semantic companion deck for Omarchy/Hyprland sessions.
 *
 * The host owns the command vocabulary. This UI only renders the returned
 * theme, workspaces, windows and shortcuts, so it never guesses a keybinding.
 * It deliberately has a tap path for every gesture path: edge swiping is a
 * shortcut, not the only way to change workspace or focus a window.
 */
@Composable
internal fun SessionControlDeck(
    visible: Boolean,
    snapshot: DesktopCompanionSnapshot?,
    loading: Boolean,
    errorMessage: String?,
    watchOnly: Boolean,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
    onInvokeAction: (DesktopCompanionAction) -> Unit,
    fullScreen: Boolean = false,
    modifier: Modifier = Modifier,
) {
    if (!visible) return

    // Refresh only while the deck is on-screen. This keeps a no-video session
    // useful without turning every connected session into a polling client.
    LaunchedEffect(Unit) {
        onRefresh()
        while (true) {
            delay(2_000)
            onRefresh()
        }
    }

    var query by remember { mutableStateOf("") }
    var menuVisible by remember { mutableStateOf(false) }
    val theme = companionTheme(snapshot?.theme)
    val surface = theme.background
    val foreground = theme.foreground
    val accent = theme.accent
    val muted = foreground
    val content = snapshot

    Surface(
        modifier = modifier.fillMaxWidth().then(if (fullScreen) Modifier.fillMaxHeight() else Modifier),
        color = surface,
        contentColor = foreground,
        shape = MaterialTheme.shapes.extraLarge,
        tonalElevation = 6.dp,
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.Top) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = snapshot?.theme?.name?.takeIf { it.isNotBlank() } ?: "Desktop companion",
                        style = MaterialTheme.typography.headlineSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = when {
                            content == null && loading -> "Connecting to desktop state…"
                            content == null -> "Desktop companion unavailable"
                            content.supported -> content.message ?: "Live desktop state"
                            else -> content.message ?: "This host does not expose desktop controls"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = mutedColor(foreground),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                StatusPill(
                    label = when {
                        watchOnly -> "View only"
                        errorMessage != null -> "Stale"
                        loading -> "Syncing"
                        else -> "Live"
                    },
                    color = if (watchOnly) accent else if (errorMessage != null) MaterialTheme.colorScheme.error else accent,
                    icon = if (watchOnly) Icons.Rounded.Visibility else Icons.Rounded.Wifi,
                )
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, contentDescription = "Close control deck")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DeckTab("Desktop", selected = !menuVisible, icon = Icons.Rounded.DesktopWindows) { menuVisible = false }
                DeckTab("Menu", selected = menuVisible, icon = Icons.Rounded.Tune) { menuVisible = true }
                IconButton(onClick = onRefresh, enabled = !loading) {
                    Icon(Icons.Rounded.Refresh, contentDescription = "Refresh desktop state")
                }
            }

            when {
                loading && content == null -> {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 22.dp),
                        horizontalArrangement = Arrangement.Center,
                    ) { CircularProgressIndicator(color = accent) }
                }
                errorMessage != null && content == null -> {
                    DeckMessage(errorMessage, muted, onRefresh)
                }
                content == null || !content.supported -> {
                    DeckMessage(content?.message ?: "Desktop controls are not available for this host.", muted, onRefresh)
                }
                else -> {
                    content.operation?.let { operation ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (operation.status == "running") CircularProgressIndicator(modifier = Modifier.size(18.dp), color = accent, strokeWidth = 2.dp)
                            Text(
                                text = when (operation.status) {
                                    "running" -> "${operation.label}…"
                                    "succeeded" -> "${operation.label}: done"
                                    "failed" -> "${operation.label}: ${operation.message ?: "could not complete"}"
                                    else -> operation.label
                                },
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    if (menuVisible) {
                        if (watchOnly || errorMessage != null) {
                            Text(if (watchOnly) "View only: browse the menu without changing the desktop." else "Refresh to re-enable desktop actions.", style = MaterialTheme.typography.bodySmall, color = mutedColor(foreground))
                        }
                        CompanionMenu(
                            items = content.menu,
                            actionsEnabled = !watchOnly && errorMessage == null && content.operation?.status != "running",
                            foreground = foreground,
                            accent = accent,
                            onInvokeAction = onInvokeAction,
                        )
                    } else {
                        CompanionContent(
                            snapshot = content,
                            query = query,
                            onQueryChange = { query = it },
                            watchOnly = watchOnly,
                            actionsStale = errorMessage != null,
                            accent = accent,
                            foreground = foreground,
                            onInvokeAction = onInvokeAction,
                        )
                    }
                    Text(
                        "Screen sharing · Sunshine integration is in development",
                        modifier = Modifier.padding(top = 2.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = mutedColor(foreground),
                    )
                }
            }
        }
    }
}

@Composable
private fun DeckTab(label: String, selected: Boolean, icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label) },
        leadingIcon = { Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp)) },
        modifier = Modifier.heightIn(min = 48.dp),
        colors = FilterChipDefaults.filterChipColors(
            labelColor = MaterialTheme.colorScheme.onSurface,
            selectedLabelColor = MaterialTheme.colorScheme.onSurface,
            iconColor = MaterialTheme.colorScheme.onSurfaceVariant,
            selectedLeadingIconColor = MaterialTheme.colorScheme.primary,
            selectedContainerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.18f),
        ),
    )
}

@Composable
private fun StatusPill(label: String, color: Color, icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Surface(
        color = color.copy(alpha = 0.16f),
        contentColor = color,
        shape = MaterialTheme.shapes.small,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp))
            Text(label, style = MaterialTheme.typography.labelMedium)
        }
    }
}

private fun mutedColor(foreground: Color): Color = foreground.copy(alpha = 0.72f)

@Composable
private fun CompanionContent(
    snapshot: DesktopCompanionSnapshot,
    query: String,
    onQueryChange: (String) -> Unit,
    watchOnly: Boolean,
    actionsStale: Boolean,
    accent: Color,
    foreground: Color,
    onInvokeAction: (DesktopCompanionAction) -> Unit,
) {
    val enabled = !watchOnly && !actionsStale
    val normalizedQuery = query.trim().lowercase()
    val windows = snapshot.windows.filter { window ->
        normalizedQuery.isBlank() || listOf(window.title, window.app, window.address).any { it.contains(normalizedQuery, true) }
    }
    val shortcuts = snapshot.shortcuts.filter { shortcut ->
        normalizedQuery.isBlank() || listOf(shortcut.label, shortcut.shortcut, shortcut.id).any { it.contains(normalizedQuery, true) }
    }
    val muted = foreground

    if (watchOnly) {
        Text("Watch-only mode: desktop actions are paused.", color = MaterialTheme.colorScheme.error)
    } else if (actionsStale) {
        Text("Desktop state is stale; refresh before using actions.", color = MaterialTheme.colorScheme.error)
    }

    WorkspaceRail(
        workspaces = snapshot.workspaces,
        enabled = enabled,
        accent = accent,
        muted = muted,
        foreground = foreground,
        onInvokeAction = onInvokeAction,
    )

    OutlinedTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
        trailingIcon = if (query.isNotEmpty()) {
            { IconButton(onClick = { onQueryChange("") }) { Icon(Icons.Rounded.Close, contentDescription = "Clear search") } }
        } else null,
        label = { Text("Find a window or action") },
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = foreground,
            unfocusedTextColor = foreground,
            focusedLabelColor = accent,
            unfocusedLabelColor = muted,
            focusedBorderColor = accent,
            unfocusedBorderColor = muted,
            cursorColor = accent,
        ),
    )

    if (windows.isNotEmpty()) {
        Text("Windows", style = MaterialTheme.typography.titleMedium)
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            windows.forEach { window -> WindowRow(window, enabled, muted, accent, onInvokeAction) }
        }
    }

    if (shortcuts.isNotEmpty()) {
        Text("Host actions", style = MaterialTheme.typography.titleMedium)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(shortcuts, key = { it.id }) { shortcut ->
                FilterChip(
                    selected = false,
                    onClick = { if (enabled) onInvokeAction(DesktopCompanionAction("shortcut", shortcut.id)) },
                    enabled = enabled,
                    colors = FilterChipDefaults.filterChipColors(
                        labelColor = foreground,
                        selectedLabelColor = foreground,
                        containerColor = foreground.copy(alpha = 0.08f),
                        selectedContainerColor = accent.copy(alpha = 0.24f),
                    ),
                    label = { Text(shortcut.label) },
                    leadingIcon = { Icon(Icons.AutoMirrored.Rounded.Launch, contentDescription = null, modifier = Modifier.size(18.dp)) },
                )
            }
        }
    }
    if (windows.isEmpty() && shortcuts.isEmpty()) {
        Text(
            if (normalizedQuery.isBlank()) "No windows or host actions are available yet." else "Nothing matches “${query.take(60)}”.",
            style = MaterialTheme.typography.bodyMedium,
            color = muted,
        )
    }
}

@Composable
private fun WorkspaceRail(
        workspaces: List<DesktopCompanionWorkspace>,
    enabled: Boolean,
    accent: Color,
    muted: Color,
    foreground: Color,
    onInvokeAction: (DesktopCompanionAction) -> Unit,
) {
    if (workspaces.isEmpty()) return
    val density = LocalDensity.current
    val swipeThresholdPx = with(density) { 48.dp.toPx() }
    Column(
        modifier = Modifier.pointerInput(workspaces, enabled) {
            var accumulatedDrag = 0f
            detectHorizontalDragGestures(
                onHorizontalDrag = { change, amount ->
                    change.consume()
                    accumulatedDrag += amount
                },
                onDragEnd = {
                    companionWorkspaceTargetIndex(
                        activeIndex = workspaces.indexOfFirst { it.active }.takeIf { it >= 0 },
                        dragDistance = accumulatedDrag,
                        workspaceCount = workspaces.size,
                        thresholdPx = swipeThresholdPx,
                    )?.let { target ->
                        if (enabled) {
                            onInvokeAction(DesktopCompanionAction("workspace", workspaces[target].id.toString()))
                        }
                    }
                    accumulatedDrag = 0f
                },
                onDragCancel = { accumulatedDrag = 0f },
            )
        },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Tune, contentDescription = null, tint = accent)
            Text("Workspaces", modifier = Modifier.padding(start = 8.dp))
            Text(
                "Swipe or tap",
                modifier = Modifier.padding(start = 8.dp),
                style = MaterialTheme.typography.bodySmall,
                color = muted,
            )
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(workspaces, key = { it.id }) { workspace ->
                FilterChip(
                    selected = workspace.active,
                    onClick = { if (enabled) onInvokeAction(DesktopCompanionAction("workspace", workspace.id.toString())) },
                    enabled = enabled,
                    colors = FilterChipDefaults.filterChipColors(
                        labelColor = foreground,
                        selectedLabelColor = foreground,
                        containerColor = foreground.copy(alpha = 0.08f),
                        selectedContainerColor = accent.copy(alpha = 0.24f),
                    ),
                    label = { Text(workspace.name.ifBlank { workspace.id.toString() }) },
                )
            }
        }
    }
}

@Composable
private fun WindowRow(window: DesktopCompanionWindow, enabled: Boolean, muted: Color, accent: Color, onInvokeAction: (DesktopCompanionAction) -> Unit) {
    Card(
        onClick = { if (enabled) onInvokeAction(DesktopCompanionAction("focus_window", window.address)) },
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        colors = CardDefaults.cardColors(containerColor = muted.copy(alpha = 0.08f), contentColor = muted),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(window.title.ifBlank { window.app }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    "${window.app} · workspace ${window.workspaceId}",
                    style = MaterialTheme.typography.bodySmall,
                    color = muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (window.focused) Text("Focused", style = MaterialTheme.typography.labelSmall, color = accent)
        }
    }
}

@Composable
private fun DeckMessage(message: String, muted: Color, onRefresh: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(message, color = muted)
        Button(onClick = onRefresh) { Text("Try again") }
    }
}

private data class CompanionThemeColors(val background: Color, val foreground: Color, val accent: Color)

private fun companionTheme(theme: DesktopCompanionTheme?): CompanionThemeColors {
    val fallback = CompanionThemeColors(
        background = MaterialThemeFallback.background,
        foreground = MaterialThemeFallback.foreground,
        accent = MaterialThemeFallback.accent,
    )
    if (theme == null) return fallback
    val background = parseHexColor(theme.background) ?: return fallback
    val foreground = parseHexColor(theme.foreground) ?: return fallback
    val accent = parseHexColor(theme.accent) ?: return fallback
    return if (companionContrastRatio(background, foreground) >= 4.5f && companionContrastRatio(background, accent) >= 3f) {
        CompanionThemeColors(background, foreground, accent)
    } else {
        fallback
    }
}

private object MaterialThemeFallback {
    val background = Color(0xFF0F172A)
    val foreground = Color(0xFFE2E8F0)
    val accent = Color(0xFF00C2FF)
}

private fun parseHexColor(value: String): Color? {
    val normalized = value.trim().removePrefix("#")
    if (normalized.length != 6 && normalized.length != 8) return null
    val parsed = normalized.toLongOrNull(16) ?: return null
    val argb = if (normalized.length == 6) (0xFF000000L or parsed) else parsed
    return Color(argb.toInt())
}

/** Returns the destination workspace after a committed horizontal swipe. */
internal fun companionWorkspaceTargetIndex(
    activeIndex: Int?,
    dragDistance: Float,
    workspaceCount: Int,
    thresholdPx: Float = 48f,
): Int? {
    if (activeIndex == null || workspaceCount == 0 || kotlin.math.abs(dragDistance) < thresholdPx) return null
    val active = activeIndex.coerceIn(0, workspaceCount - 1)
    return (active + if (dragDistance < 0f) 1 else -1).coerceIn(0, workspaceCount - 1)
}

internal fun companionContrastRatio(first: Color, second: Color): Float {
    fun channel(value: Float): Float = if (value <= 0.04045f) value / 12.92f else ((value + 0.055f) / 1.055f).pow(2.4f)
    fun luminance(color: Color): Float = 0.2126f * channel(color.red) + 0.7152f * channel(color.green) + 0.0722f * channel(color.blue)
    val light = max(luminance(first), luminance(second))
    val dark = minOf(luminance(first), luminance(second))
    return (light + 0.05f) / (dark + 0.05f)
}
