package com.lumina.ui.components.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.TransportType
import com.lumina.ui.components.LuminaConnectionDialog
import com.lumina.ui.components.LuminaSearchField
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.*
import com.lumina.ui.viewmodel.friendlyPlatformLabel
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

internal fun RemoteHost.computerSearchDetail(): String {
    val service = when (capabilities.transport) {
        TransportType.VNC -> "VNC"
        TransportType.RDP -> "RDP"
        else -> "Lumina"
    }
    return listOfNotNull(service, friendlyPlatformLabel(platform), address?.takeIf { it.isNotBlank() }).joinToString(" · ")
}

@Composable
internal fun ComputerSearchDialog(
    entries: List<ComputerSearchEntry>,
    onDismiss: () -> Unit,
    onAdd: () -> Unit,
    /** What the person had already typed on the home screen. */
    initialQuery: String = "",
) {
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
    LuminaConnectionDialog(
        title = searchLabel,
        onDismiss = onDismiss,
        scrollKey = query,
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
            onSubmit = { results.getOrNull(selectedIndex.takeIf { it >= 0 } ?: 0)?.let(::connect) },
            fieldModifier = Modifier.onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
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
        )
        LaunchedEffect(Unit) { focus.requestFocus() }
        if (results.isEmpty()) {
            Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(Res.string.home_search_empty), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(Res.string.home_search_empty_help), color = MaterialTheme.colorScheme.onSurfaceVariant)
                OmarchyTextButton(onClick = {
                    onDismiss()
                    onAdd()
                }) { Text(stringResource(Res.string.ux_add_computer)) }
            }
        } else {
            Column(Modifier.fillMaxWidth()) {
                results.forEachIndexed { index, entry ->
                    key(entry.id) {
                        val bringIntoView = remember { BringIntoViewRequester() }
                        LaunchedEffect(selectedId) {
                            if (selectedId == entry.id) bringIntoView.bringIntoView()
                        }
                        Surface(
                            onClick = { connect(entry) },
                            modifier = Modifier.fillMaxWidth().bringIntoViewRequester(bringIntoView).semantics {
                                role = Role.Button
                                selected = selectedIndex >= 0 && index == selectedIndex
                            },
                            shape = RectangleShape,
                            color = if (selectedIndex >= 0 && index == selectedIndex) {
                                MaterialTheme.colorScheme.primary.copy(
                                    alpha = .12f,
                                ).compositeOver(MaterialTheme.colorScheme.surfaceContainerLow)
                            } else {
                                MaterialTheme.colorScheme.surfaceContainerLow
                            },
                            contentColor = MaterialTheme.colorScheme.onSurface,
                        ) {
                            Row(
                                Modifier.heightIn(min = 64.dp).padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                val swatch = entry.swatch
                                if (swatch != null) {
                                    // A theme shows its own page and accent, as in the session palette.
                                    Box(
                                        Modifier.size(20.dp).background(swatch.background, RoundedCornerShape(3.dp))
                                            .border(1.dp, swatch.foreground.copy(alpha = 0.3f), RoundedCornerShape(3.dp)),
                                        contentAlignment = Alignment.BottomCenter,
                                    ) {
                                        Box(
                                            Modifier.padding(
                                                start = 4.dp,
                                                end = 4.dp,
                                                bottom = 4.dp,
                                            ).fillMaxWidth().height(5.dp).background(swatch.accent),
                                        )
                                    }
                                } else {
                                    Icon(
                                        entry.icon ?: OmarchyHomeIcons.Computer,
                                        null,
                                        Modifier.size(20.dp),
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        entry.name,
                                        style = MaterialTheme.typography.titleMedium,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        entry.detail,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                when {
                                    entry.current -> Text(
                                        "Current",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    entry.kind == LauncherKind.Computer ->
                                        Icon(OmarchyHomeIcons.Forward, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                                    entry.kind == LauncherKind.Theme -> Unit
                                    else -> Text(
                                        "Action",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
