package com.lumina.ui.components.home

import com.lumina.ui.theme.LuminaIconSize
import com.lumina.ui.theme.LuminaCorners
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.TransportType
import com.lumina.ui.components.LuminaPaletteFrame
import com.lumina.ui.components.LuminaPaletteRow
import com.lumina.ui.components.LuminaSearchField
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import com.lumina.ui.viewmodel.friendlyPlatformLabel
import com.lumina.ui.viewmodel.isUnverifiedTailnetDevice
import org.jetbrains.compose.resources.stringResource

/** What a launcher entry is: a computer to connect to, an app action, or a theme to wear. */
internal enum class LauncherKind { Computer, Action, Theme }

/**
 * One launcher entry. Computers invoke their existing connection path; actions and themes
 * run [onConnect] the same way, so Enter always means "do this".
 */
internal data class ComputerSearchEntry(
    val id: String,
    val name: String,
    val detail: String,
    val kind: LauncherKind = LauncherKind.Computer,
    val icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    /** A theme entry's own palette, drawn as its swatch. */
    val swatch: com.lumina.ui.theme.OmarchyWebsiteTheme? = null,
    /** The theme Lumina is wearing now. */
    val current: Boolean = false,
    /** A presence-only peer is a device, even though it shares the computer connection action. */
    val kindLabel: String? = null,
    val onConnect: () -> Unit,
)

/**
 * Entries matching every word, computers before actions before themes. Themes wait for a
 * query, like Omarchy's own theme menu: an empty launcher is for going somewhere.
 */
internal fun filterLauncher(entries: List<ComputerSearchEntry>, query: String): List<ComputerSearchEntry> {
    val words = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return entries
        .filter { entry -> words.isNotEmpty() || entry.kind != LauncherKind.Theme }
        .filter { entry -> words.all { word -> "${entry.name} ${entry.detail}".contains(word, ignoreCase = true) } }
        .sortedBy { it.kind.ordinal }
}

/** [platformLabel] is the resolved [friendlyPlatformLabel] for this host. */
internal fun RemoteHost.computerSearchDetail(platformLabel: String): String {
    val service = when (capabilities.transport) {
        TransportType.VNC -> "VNC"
        TransportType.RDP -> "RDP"
        TransportType.GLIFF -> "Gliff"
        // Lumina is the default; only other protocols are worth naming.
        else -> null
    }
    return listOfNotNull(service, platformLabel, address?.takeIf { it.isNotBlank() }).joinToString(" · ")
}

/** [platformLabel] and [deviceLabel] are resolved copy: the host's kind and the generic "device" kind label. */
internal fun RemoteHost.computerSearchEntry(platformLabel: String, deviceLabel: String, onConnect: () -> Unit): ComputerSearchEntry =
    ComputerSearchEntry(
        "lumina:$id",
        com.lumina.ui.text.computerDisplayName(displayName),
        computerSearchDetail(platformLabel),
        icon = homeDeviceIcon(),
        kindLabel = if (isUnverifiedTailnetDevice(this)) deviceLabel else null,
        onConnect = onConnect,
    )

@Composable
internal fun ComputerSearchDialog(
    entries: List<ComputerSearchEntry>,
    onDismiss: () -> Unit,
    onAdd: () -> Unit,
    /** What the person had already typed on the home screen. */
    initialQuery: String = "",
) {
    val l10nMoveEnterOpenEsc = stringResource(Res.string.home_move_enter_open_esc_close_type)
    val l10nCurrent = stringResource(Res.string.home_current)
    val l10nComputer = stringResource(Res.string.home_computer)
    val l10nTheme = stringResource(Res.string.home_theme)
    val l10nAction = stringResource(Res.string.home_action)
    val searchLabel = stringResource(Res.string.home_launcher_title)
    var query by remember { mutableStateOf(initialQuery) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    val results = remember(entries, query) { filterLauncher(entries, query) }
    val selectedIndex = results.indexOfFirst { it.id == selectedId }
    val focus = remember { FocusRequester() }
    fun connect(entry: ComputerSearchEntry) {
        onDismiss()
        entry.onConnect()
    }
    val listState = rememberLazyListState()
    LaunchedEffect(selectedIndex) { if (selectedIndex >= 0) listState.animateScrollToItem(selectedIndex) }
    LuminaPaletteFrame(
        onDismiss = onDismiss,
        footer = l10nMoveEnterOpenEsc,
        onKeyEvent = { event ->
            if (event.type != KeyEventType.KeyDown) return@LuminaPaletteFrame false
            when (event.key) {
                Key.DirectionDown, Key.DirectionUp -> {
                    if (results.isNotEmpty()) {
                        val nextIndex = when {
                            selectedIndex < 0 && event.key == Key.DirectionDown -> 0
                            selectedIndex < 0 -> results.lastIndex
                            event.key == Key.DirectionDown -> (selectedIndex + 1).coerceAtMost(results.lastIndex)
                            else -> (selectedIndex - 1).coerceAtLeast(0)
                        }
                        selectedId = results[nextIndex].id
                    }
                    true
                }
                Key.Enter, Key.NumPadEnter -> {
                    results.getOrNull(selectedIndex.takeIf { it >= 0 } ?: 0)?.let(::connect)
                    true
                }
                Key.Escape -> {
                    onDismiss()
                    true
                }
                else -> false
            }
        },
    ) {
        LuminaSearchField(
            query = query,
            onQueryChange = {
                query = it
                selectedId = null
            },
            label = searchLabel,
            placeholder = stringResource(Res.string.home_search_placeholder),
            focusRequester = focus,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
            colors = com.lumina.ui.components.bareSearchFieldColors(),
            onSubmit = { results.getOrNull(selectedIndex.takeIf { it >= 0 } ?: 0)?.let(::connect) },
        )
        LaunchedEffect(Unit) { focus.requestFocus() }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
        if (results.isEmpty()) {
            Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(Res.string.home_search_empty), style = MaterialTheme.typography.titleSmall)
                Text(
                    stringResource(Res.string.home_search_empty_help),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OmarchyTextButton(onClick = {
                    onDismiss()
                    onAdd()
                }) { Text(stringResource(Res.string.ux_add_computer)) }
            }
        } else {
            // Unselected, Enter opens the first result, so it shows as chosen.
            val shown = selectedIndex.takeIf { it >= 0 } ?: 0
            LazyColumn(Modifier.heightIn(max = 420.dp), state = listState) {
                itemsIndexed(results, key = { _, entry -> entry.id }) { index, entry ->
                    LuminaPaletteRow(
                        title = entry.name,
                        highlight = query,
                        detail = entry.detail,
                        trailing = entry.kindLabel ?: when {
                            entry.current -> l10nCurrent
                            entry.kind == LauncherKind.Computer -> l10nComputer
                            entry.kind == LauncherKind.Theme -> l10nTheme
                            else -> l10nAction
                        },
                        trailingAccent = entry.current,
                        selected = index == shown,
                        onClick = { connect(entry) },
                    ) {
                        val swatch = entry.swatch
                        if (swatch != null) {
                            ThemeSwatch(swatch.background, swatch.foreground, swatch.accent)
                        } else {
                            Icon(
                                entry.icon ?: OmarchyHomeIcons.Computer,
                                null,
                                Modifier.size(LuminaIconSize.Small),
                                tint = if (index ==
                                    shown
                                ) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** A theme's own colors: its page, with the accent along the bottom. */
@Composable
internal fun ThemeSwatch(
    background: androidx.compose.ui.graphics.Color,
    foreground: androidx.compose.ui.graphics.Color,
    accent: androidx.compose.ui.graphics.Color,
) {
    Box(
        Modifier.size(16.dp).background(background, LuminaCorners.Control)
            .border(androidx.compose.ui.unit.Dp.Hairline, foreground.copy(alpha = 0.35f), LuminaCorners.Control),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Box(Modifier.fillMaxWidth().height(5.dp).padding(horizontal = 4.dp).padding(bottom = 4.dp).background(accent))
    }
}
