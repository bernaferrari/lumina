package com.lumina.ui.components.session

import com.lumina.ui.theme.LuminaIconSize
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.CompanionFavorite
import com.lumina.domain.model.CompanionFavoriteSource
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionMenuItem
import com.lumina.engine.protocol.DesktopCompanionOperation
import com.lumina.ui.components.LuminaSearchField
import com.lumina.ui.components.OmarchyAlertDialog
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.platform.LuminaBackHandler
import com.lumina.ui.res.*
import com.lumina.ui.text.fill
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/** Local navigation over host metadata; only a leaf selection crosses the network. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun CompanionMenu(
    items: List<DesktopCompanionMenuItem>,
    actionsEnabled: Boolean,
    foreground: Color,
    accent: Color,
    onInvokeAction: (DesktopCompanionAction) -> Unit,
    favorites: List<CompanionFavorite> = emptyList(),
    onToggleFavorite: (CompanionFavorite) -> Unit = {},
    operation: DesktopCompanionOperation? = null,
    loading: Boolean = false,
    onLoadIcons: CompanionIconLoader? = null,
    onDismiss: () -> Unit,
) {
    val l10nClearMenuSearch = stringResource(Res.string.session_clear_menu_search)
    val l10nSearchTheOmarchyMenu = stringResource(Res.string.session_search_the_omarchy_menu)
    val l10nSearch = stringResource(Res.string.session_search)
    val l10nLoadingAppsAndCommands = stringResource(Res.string.session_loading_apps_and_commands)
    val l10nNoMenuItemsMatch = stringResource(Res.string.session_no_menu_items_match)
    val l10nThisHostHasNo = stringResource(Res.string.session_this_host_has_no_menu_items)
    val l10nBrowse = stringResource(Res.string.session_browse)
    val l10nRun = stringResource(Res.string.session_run)
    val l10nOperationRunning = localizedCompanionOperationUnavailableReason(operation)
    val l10nBackToFolder = stringResource(Res.string.sui_back_to_folder)
    val l10nOmarchyMenu = stringResource(Res.string.session_omarchy_menu)
    val localizedSearchMenu = stringResource(Res.string.ui_search_menu_13a91d)
    val installItem = stringResource(Res.string.menu_install_app)
    val defaultAgentItem = stringResource(Res.string.menu_default_agent_item)

    var folderId by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var confirmation by remember { mutableStateOf<DesktopCompanionMenuItem?>(null) }
    val menu = remember(items) { CompanionMenuIndex(items) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    // Host refresh may remove a folder. Fall back to the root without retaining stale actions.
    val folder = folderId?.let(menu::folder)
    val currentId = folder?.id
    val visible = menu.visibleItems(currentId, query)
    val list = remember(currentId, query) { LazyListState() }
    val visibleIcons by remember(list, visible) {
        androidx.compose.runtime.derivedStateOf {
            val indices = list.layoutInfo.visibleItemsInfo.map { it.index }
            (if (indices.isEmpty()) visible.take(8) else indices.mapNotNull(visible::getOrNull)).mapNotNull { it.icon }
        }
    }
    val loadedIcons = rememberCompanionIconAssets(visibleIcons, onLoadIcons)
    var highlighted by remember(currentId, query) { mutableStateOf<String?>(null) }
    fun activate(item: DesktopCompanionMenuItem) {
        if (menu.isFolder(item)) {
            folderId = item.id
            query = ""
        } else if (actionsEnabled && !companionOperationBlocksAction(item.action ?: return, operation)) {
            if (isDestructiveMenuItem(item)) confirmation = item else item.action?.let(onInvokeAction)
        }
    }

    val navigateBack: () -> Unit = {
        if (query.isNotEmpty()) {
            query = ""
        } else if (folder != null) {
            folderId = folder.parentId
        } else {
            onDismiss()
        }
    }
    LuminaBackHandler(onBack = navigateBack)
    Column(
        Modifier.fillMaxWidth().onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                navigateBack()
                true
            } else {
                false
            }
        },
    ) {
        // The Tools tab names the root; a header appears only to lead back out of a folder.
        if (folder != null) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 4.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = navigateBack) {
                    Icon(
                        com.lumina.ui.components.home.OmarchyHomeIcons.Back,
                        contentDescription = if (query.isNotEmpty()) {
                            l10nClearMenuSearch
                        } else {
                            l10nBackToFolder.fill(menu.folder(folder.parentId)?.label ?: l10nOmarchyMenu)
                        },
                    )
                }
                Text(
                    folder.label,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Column(Modifier.weight(1f, fill = false).padding(horizontal = 12.dp, vertical = 8.dp)) {
            LuminaSearchField(
                autoFocus = true,
                query = query,
                onQueryChange = { query = it },
                label = localizedSearchMenu,
                placeholder = if (folder == null) l10nSearchTheOmarchyMenu else l10nSearch.fill(folder.label.lowercase()),
                onSubmit = { visible.firstOrNull { it.id == highlighted }?.let(::activate) ?: visible.firstOrNull()?.let(::activate) },
                fieldModifier = Modifier.onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.DirectionDown, Key.DirectionUp -> {
                            val old = visible.indexOfFirst { it.id == highlighted }
                            val index = if (event.key == Key.DirectionDown) {
                                (old + 1).coerceAtMost(visible.lastIndex)
                            } else if (old < 0) {
                                visible.lastIndex
                            } else {
                                (old - 1).coerceAtLeast(0)
                            }
                            visible.getOrNull(index)?.let {
                                highlighted = it.id
                                scope.launch { list.scrollToItem(index) }
                            }
                            true
                        }
                        Key.Enter -> {
                            (visible.firstOrNull { it.id == highlighted } ?: visible.firstOrNull())?.let(::activate)
                            true
                        }
                        else -> false
                    }
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = foreground,
                    unfocusedTextColor = foreground,
                    focusedLabelColor = accent,
                    unfocusedLabelColor = foreground,
                    focusedBorderColor = accent,
                    unfocusedBorderColor = Color.Transparent,
                    cursorColor = accent,
                ),
            )
            if (visible.isEmpty()) {
                Text(
                    when {
                        loading && items.isEmpty() -> l10nLoadingAppsAndCommands
                        query.isNotBlank() -> l10nNoMenuItemsMatch.fill(query.take(80))
                        else -> l10nThisHostHasNo
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(16.dp).semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite },
                )
            }
            LazyColumn(
                modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                state = list,
            ) {
                items(visible, key = { it.id }) { item ->
                    val isFolder = menu.isFolder(item)
                    val displayLabel = companionMenuActionLabel(item, installItem, defaultAgentItem)
                    val operationBlocked = item.action?.let { companionOperationBlocksAction(it, operation) } == true
                    val canInvoke = isFolder || (actionsEnabled && item.action != null && !operationBlocked)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .combinedClickable(
                                enabled = canInvoke,
                                role = Role.Button,
                                onClick = { activate(item) },
                                onLongClick = if (!isFolder && item.action != null) {
                                    { onToggleFavorite(CompanionFavorite(CompanionFavoriteSource.MENU, item.id, item.label)) }
                                } else {
                                    null
                                },
                            )
                            .background(if (highlighted == item.id) accent.copy(alpha = .12f) else Color.Transparent)
                            .semantics {
                                contentDescription = if (isFolder) l10nBrowse.fill(displayLabel) else l10nRun.fill(displayLabel)
                                selected = highlighted == item.id
                                if (operationBlocked) {
                                    stateDescription = l10nOperationRunning
                                }
                            }
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val icon = resolveCompanionIcon(item.icon, loadedIcons)
                        val bitmap = remember(icon) { icon?.let { decodeCompanionIcon(it.dataBase64, it.mimeType, it.width, it.height) } }
                        Box(Modifier.padding(end = 14.dp).size(22.dp), contentAlignment = Alignment.Center) {
                            if (bitmap != null) {
                                Image(
                                    bitmap,
                                    contentDescription = null,
                                    modifier = Modifier.fillMaxSize(),
                                    colorFilter = if (item.icon?.kind == "menu_glyph") {
                                        androidx.compose.ui.graphics.ColorFilter.tint(MaterialTheme.colorScheme.onSurface)
                                    } else {
                                        null
                                    },
                                )
                            } else {
                                Icon(
                                    if (isFolder) {
                                        com.lumina.ui.components.home.OmarchyHomeIcons.Folder
                                    } else {
                                        com.lumina.ui.components.home.OmarchyHomeIcons.Apps
                                    },
                                    contentDescription = null,
                                    tint = accent,
                                    modifier = Modifier.size(LuminaIconSize.Medium),
                                )
                            }
                        }
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                displayLabel,
                                style = MaterialTheme.typography.bodyMedium.copy(
                                ),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            val detail = if (query.isNotBlank()) menu.breadcrumb(item.parentId) else item.description
                            if (!detail.isNullOrBlank()) {
                                Text(detail, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        if (isFolder) {
                            Icon(
                                com.lumina.ui.components.home.OmarchyHomeIcons.Forward,
                                contentDescription = stringResource(Res.string.menu_open_item, item.label),
                                tint = accent,
                            )
                        }
                    }
                }
            }
        }
    }
    confirmation?.let { item ->
        // Confirmation cannot resurrect an action removed or changed by a
        // host refresh, nor bypass a newly disabled/running operation.
        val confirmedAction = menu.action(item.id)?.takeIf {
            actionsEnabled && it == item.action && !companionOperationBlocksAction(it, operation)
        }
        OmarchyAlertDialog(
            onDismissRequest = { confirmation = null },
            title = { Text(stringResource(Res.string.menu_confirm_item, item.label)) },
            text = {
                Text(
                    if (confirmedAction == null) {
                        stringResource(Res.string.menu_action_unavailable)
                    } else {
                        stringResource(Res.string.menu_action_confirmation)
                    },
                )
            },
            confirmButton = {
                OmarchyTextButton(
                    enabled = confirmedAction != null,
                    onClick = {
                        confirmation = null
                        confirmedAction?.let(onInvokeAction)
                    },
                ) { Text(stringResource(Res.string.continue_label)) }
            },
            dismissButton = {
                OmarchyTextButton(onClick = { confirmation = null }) { Text(stringResource(Res.string.cancel)) }
            },
        )
    }
}

internal fun isDestructiveMenuItem(item: DesktopCompanionMenuItem): Boolean {
    val values = listOf(
        item.id.lowercase(),
        item.action?.type?.lowercase().orEmpty(),
        item.action?.target?.lowercase().orEmpty(),
    )
    return values.any { value ->
        value == "system.shutdown" ||
            value == "system.reboot" ||
            value == "system.logout" ||
            value == "system.suspend" ||
            value == "system.hibernate" ||
            value.startsWith("remove.") ||
            value.startsWith("update.config.")
    }
}

/** Bound and validate the hierarchy before using host IDs as Compose list keys. */
internal class CompanionMenuIndex(items: List<DesktopCompanionMenuItem>) {
    private val unique = items.take(1024).filter { it.id.isNotBlank() && it.label.isNotBlank() }.distinctBy { it.id }.associateBy { it.id }
    private val valid = unique.values.filter { item ->
        val seen = mutableSetOf(item.id)
        var parent = item.parentId
        var depth = 0
        var allowed = true
        while (parent != null) {
            val node = unique[parent]
            if (node == null || !seen.add(parent) || ++depth > 12) {
                allowed = false
                break
            }
            parent = node.parentId
        }
        allowed
    }
    private val byId = valid.associateBy { it.id }

    private val parentIds = valid.mapNotNullTo(mutableSetOf()) { it.parentId }
    val actions get() = valid.filterNot(::isFolder)

    fun action(id: String): DesktopCompanionAction? = byId[id]?.takeUnless(::isFolder)?.action

    fun isFolder(item: DesktopCompanionMenuItem): Boolean = item.action == null || item.id in parentIds
    fun folder(id: String?): DesktopCompanionMenuItem? = byId[id]?.takeIf(::isFolder)
    fun visibleItems(parentId: String?, query: String): List<DesktopCompanionMenuItem> {
        val search = query.trim()
        return if (search.isEmpty()) {
            valid.filter { it.parentId == parentId }
        } else {
            valid.filter { item ->
                val inSection = parentId == null || generateSequence(item.parentId) { byId[it]?.parentId }.any { it == parentId }
                inSection &&
                    (
                        item.label.contains(search, ignoreCase = true) ||
                            item.description.orEmpty().contains(search, ignoreCase = true) ||
                            breadcrumb(item.parentId).contains(search, ignoreCase = true)
                        )
            }.sortedWith(
                compareBy<DesktopCompanionMenuItem> { companionMenuSearchPriority(it.action) }
                    .thenBy { !it.label.equals(search, ignoreCase = true) },
            )
        }
    }
    fun breadcrumb(id: String?, separator: String = " / "): String {
        val labels = mutableListOf<String>()
        var cursor = id
        repeat(13) {
            val item = byId[cursor] ?: return labels.reversed().joinToString(separator)
            labels += item.label
            cursor = item.parentId
        }
        return labels.reversed().joinToString(separator)
    }
}
