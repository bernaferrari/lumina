package com.lumina.ui.screens

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.domain.model.Platform
import com.lumina.domain.model.SavedHost
import com.lumina.ui.components.ConnectionFormField
import com.lumina.ui.components.LuminaConnectionDialog
import com.lumina.ui.components.LuminaExpressiveDialog
import com.lumina.ui.components.LuminaSearchField
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyDropdownMenu
import com.lumina.ui.components.OmarchyDropdownMenuItem
import com.lumina.ui.components.home.AddComputerButton
import com.lumina.ui.components.home.computerGroupRow
import com.lumina.ui.navigation.LocalNativeNavigation
import com.lumina.ui.navigation.PageToolbarCommand
import com.lumina.ui.platform.SavedComputersAddPlacement
import com.lumina.ui.platform.savedComputersAddPlacement
import com.lumina.ui.res.*
import com.lumina.ui.text.asString
import com.lumina.ui.text.fill
import com.lumina.ui.viewmodel.HomeViewModel
import com.lumina.ui.viewmodel.friendlyPlatformLabel
import org.jetbrains.compose.resources.stringResource

private data class AddressBookColor(val name: String, val hex: String)

/** Balanced tonal accents: distinctive without reading as status or error colors. */
private val ADDRESS_BOOK_COLORS =
    listOf(
        AddressBookColor("Cobalt", "#5277E8"),
        AddressBookColor("Jade", "#2A9D78"),
        AddressBookColor("Saffron", "#C98820"),
        AddressBookColor("Coral", "#D8616B"),
        AddressBookColor("Iris", "#846DD6"),
        AddressBookColor("Lagoon", "#2796A6"),
    )

/**
 * Saved computers: every computer in the address book, to connect, edit or remove, and Add.
 * Add sits where each platform expects it ([SavedComputersAddPlacement]); with no computers
 * yet the empty state's own button is the one way to add.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AddressBookScreen(
    onBack: () -> Unit,
    viewModel: HomeViewModel,
    addPlacement: SavedComputersAddPlacement = savedComputersAddPlacement,
) {
    val state by viewModel.container.stateFlow.collectAsState()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val listState = rememberLazyListState()

    var query by rememberSaveable { mutableStateOf("") }
    var showAddDialog by rememberSaveable { mutableStateOf(false) }
    var editingHostId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDeleteId by rememberSaveable { mutableStateOf<String?>(null) }
    // The dialogs re-resolve their host from the book, so only the id is saved.
    val editing = editingHostId?.let { id -> state.addressBook.firstOrNull { it.id == id } }
    val pendingDelete = pendingDeleteId?.let { id -> state.addressBook.firstOrNull { it.id == id } }

    // iOS 26: the system draws the bar, its title, back button and "+"; taps on "+" arrive here.
    val native = LocalNativeNavigation.current
    if (native != null) {
        LaunchedEffect(native) {
            native.pageCommands.collect { command ->
                when (command) {
                    PageToolbarCommand.ADD_COMPUTER -> showAddDialog = true
                }
            }
        }
    }
    val placement = if (native != null) SavedComputersAddPlacement.SystemToolbar else addPlacement
    val hosts = state.addressBook
    // With nothing saved the empty state's Add is the only one, so the page's own steps aside.
    val pageAdd = placement.takeIf { hosts.isNotEmpty() }
    // The app's snackbar rises above the floating Add instead of covering it.
    val snackbarClearance = com.lumina.ui.components.LocalSnackbarClearance.current
    if (snackbarClearance != null && pageAdd == SavedComputersAddPlacement.Floating) {
        androidx.compose.runtime.DisposableEffect(snackbarClearance) {
            snackbarClearance.value = 72.dp
            onDispose { snackbarClearance.value = 0.dp }
        }
    }
    // The system bar's "+" too: Swift shows it only while there is a list to add to.
    if (native != null) {
        val hasHosts = hosts.isNotEmpty()
        LaunchedEffect(native, hasHosts) { native.onPageToolbarVisible(hasHosts) }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            // Its page is laid out below the system bar, so the default insets apply as-is.
            if (native != null) return@Scaffold
            TopAppBar(
                title = { Text(stringResource(Res.string.ui_saved_computers_206ac1)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            com.lumina.ui.components.home.OmarchyHomeIcons.Back,
                            contentDescription = stringResource(Res.string.ab_back_cd),
                        )
                    }
                },
                actions = {
                    when (pageAdd) {
                        SavedComputersAddPlacement.TopBarIcon -> IconButton(
                            onClick = { showAddDialog = true },
                            modifier = Modifier.testTag(SAVED_COMPUTERS_ADD_TAG),
                        ) {
                            Icon(
                                com.lumina.ui.components.home.OmarchyHomeIcons.Add,
                                contentDescription = stringResource(Res.string.ux_add_computer),
                            )
                        }
                        // Desktop's Add sits beside the search, on the list's own edge (as on Home),
                        // not in the far corner of a wide window.
                        else -> Unit
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
        floatingActionButton = {
            if (pageAdd == SavedComputersAddPlacement.Floating) {
                // Folds to its icon while the list moves, so it covers less of the rows.
                val expanded by remember { derivedStateOf { !listState.isScrollInProgress } }
                ExtendedFloatingActionButton(
                    text = { Text(stringResource(Res.string.ux_add_computer)) },
                    icon = { Icon(com.lumina.ui.components.home.OmarchyHomeIcons.Add, contentDescription = null) },
                    onClick = { showAddDialog = true },
                    expanded = expanded,
                    modifier = Modifier.testTag(SAVED_COMPUTERS_ADD_TAG),
                    // The page's one primary action wears the accent, like Add on Home, in every theme.
                    containerColor = MaterialTheme.colorScheme.primary,
                    contentColor = MaterialTheme.colorScheme.onPrimary,
                )
            }
        },
    ) { padding ->
        // The bottom inset (home indicator, navigation bar) pads the scrolling content, not the
        // page: rows scroll under it to the window's edge instead of stopping short above it.
        val layoutDirection = LocalLayoutDirection.current
        val pagePadding = Modifier.padding(
            start = padding.calculateStartPadding(layoutDirection),
            top = padding.calculateTopPadding(),
            end = padding.calculateEndPadding(layoutDirection),
        )
        val bottomInset = padding.calculateBottomPadding()
        if (hosts.isEmpty()) {
            SavedComputersEmpty(
                onAdd = { showAddDialog = true },
                modifier = Modifier.fillMaxSize().then(pagePadding).padding(bottom = bottomInset),
            )
        } else {
            Box(Modifier.fillMaxSize().then(pagePadding), contentAlignment = Alignment.TopCenter) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
                    contentPadding =
                    androidx.compose.foundation.layout.PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 8.dp,
                        // Room for the floating Add, so the last row clears it.
                        bottom = bottomInset + if (pageAdd == SavedComputersAddPlacement.Floating) 96.dp else 24.dp,
                    ),
                ) {
                    item {
                        Row(
                            Modifier.padding(bottom = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            LuminaSearchField(
                                query = query,
                                onQueryChange = { query = it },
                                label = stringResource(Res.string.ui_find_a_computer_8d3410),
                                modifier = Modifier.weight(1f),
                            )
                            if (pageAdd == SavedComputersAddPlacement.Header) {
                                AddComputerButton(
                                    onAdd = { showAddDialog = true },
                                    label = stringResource(Res.string.ux_add_computer),
                                    modifier = Modifier.testTag(SAVED_COMPUTERS_ADD_TAG),
                                )
                            }
                        }
                    }
                    val matchingHosts = hosts.filter {
                        query.isBlank() || it.displayName.contains(query, true) || it.notes.contains(query, true)
                    }
                    if (matchingHosts.isEmpty()) {
                        item {
                            Text(
                                stringResource(Res.string.ui_no_computers_match_your_search_103c5f),
                                modifier = Modifier.padding(16.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    // One grouped list with hairlines between rows, like Home's computers and Settings.
                    itemsIndexed(matchingHosts, key = { _, host -> host.id }) { index, host ->
                        SavedHostRow(
                            host = host,
                            position = com.lumina.ui.components.home.computerGroupRowPosition(index, matchingHosts.size),
                            onConnect = { viewModel.connectToSavedHost(host) },
                            onEdit = { editingHostId = host.id },
                            onDelete = { pendingDeleteId = host.id },
                        )
                    }
                }
            }
        }
    }

    if (showAddDialog) {
        AddressBookEntryDialog(
            title = stringResource(Res.string.ab_add_title),
            initialHostId = "",
            initialDisplayName = "",
            initialPlatform = Platform.WEB,
            initialNotes = "",
            initialColorHex = null,
            hostIdEditable = true,
            onDismiss = { showAddDialog = false },
            onConfirm = { hostId, name, platform, notes, color ->
                viewModel.addSavedHost(hostId, name, platform, notes, color)
                showAddDialog = false
            },
        )
    }

    editing?.let { host ->
        AddressBookEntryDialog(
            title = stringResource(Res.string.ab_edit_title),
            initialHostId = host.hostId,
            initialDisplayName = host.displayName,
            initialPlatform = host.platform,
            initialNotes = host.notes,
            initialColorHex = host.colorHex,
            hostIdEditable = false,
            onDismiss = { editingHostId = null },
            onConfirm = { _, name, platform, notes, color ->
                viewModel.updateSavedHost(
                    host.copy(displayName = name, platform = platform, notes = notes, colorHex = color),
                )
                editingHostId = null
            },
        )
    }

    pendingDelete?.let { host ->
        LuminaExpressiveDialog(
            visible = true,
            onDismiss = { pendingDeleteId = null },
            title = stringResource(Res.string.ab_remove_title, host.displayName),
            confirmLabel = stringResource(Res.string.remove),
            destructive = true,
            onConfirm = {
                viewModel.removeFromAddressBook(host.id)
                pendingDeleteId = null
            },
        ) {
            Text(
                stringResource(Res.string.ab_remove_desc),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Nothing saved yet: what this page is for, and the one button that fills it. */
@Composable
private fun SavedComputersEmpty(onAdd: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            com.lumina.ui.components.home.OmarchyHomeIcons.Route,
            contentDescription = null,
            modifier = Modifier.size(56.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(16.dp))
        Text(
            stringResource(Res.string.ab_no_saved),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(Res.string.ab_no_saved_desc),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 360.dp),
        )
        Spacer(Modifier.height(24.dp))
        AddComputerButton(
            onAdd = onAdd,
            label = stringResource(Res.string.ux_add_computer),
            modifier = Modifier.testTag(SAVED_COMPUTERS_EMPTY_ADD_TAG),
        )
    }
}

/** Test tag of the page's own Add (floating, top bar or header), when it shows. */
internal const val SAVED_COMPUTERS_ADD_TAG = "saved-computers-add"

/** Test tag of the empty state's Add. */
internal const val SAVED_COMPUTERS_EMPTY_ADD_TAG = "saved-computers-empty-add"

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SavedHostRow(
    host: SavedHost,
    position: com.lumina.ui.components.home.ComputerGroupRowPosition,
    onConnect: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val l10nOptionsFor = stringResource(Res.string.screens_options_for)
    val accent = host.colorHex?.let(::parseHexColor) ?: MaterialTheme.colorScheme.primary
    val name = com.lumina.ui.text.computerDisplayName(host.displayName)
    var menuOpen by remember { mutableStateOf(false) }
    Box(
        Modifier.fillMaxWidth()
            .computerGroupRow(position)
            .clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = onConnect),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(color = accent.copy(alpha = 0.15f), shape = RoundedCornerShape(4.dp), modifier = Modifier.size(40.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    Text((name.firstOrNull() ?: '?').uppercaseChar().toString(), style = MaterialTheme.typography.titleMedium)
                }
            }
            Spacer(Modifier.width(14.dp))
            // The same name and detail type as Home's computer rows.
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    name,
                    style = MaterialTheme.typography.titleMedium.copy(
                        fontSize = 15.sp,
                        lineHeight = 20.sp,
                        fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                        letterSpacing = 0.sp,
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    friendlyPlatformLabel(host.platform).asString(),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 0.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (host.notes.isNotBlank()) {
                    Text(
                        host.notes,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Box {
                IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(48.dp)) {
                    Icon(
                        com.lumina.ui.components.home.OmarchyHomeIcons.More,
                        l10nOptionsFor.fill(name),
                        Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OmarchyDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    OmarchyDropdownMenuItem(text = { Text(stringResource(Res.string.ab_edit_title)) }, onClick = {
                        menuOpen = false
                        onEdit()
                    })
                    OmarchyDropdownMenuItem(text = { Text(stringResource(Res.string.ui_remove_from_library_8e7161)) }, onClick = {
                        menuOpen = false
                        onDelete()
                    })
                }
            }
        }
    }
}

/** [Platform] saved through its enum name, so a choice outlives recomposition. */
private val platformSaver = Saver<Platform, String>(
    save = { it.name },
    restore = { runCatching { Platform.valueOf(it) }.getOrDefault(Platform.WEB) },
)

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AddressBookEntryDialog(
    title: String,
    initialHostId: String,
    initialDisplayName: String,
    initialPlatform: Platform,
    initialNotes: String,
    initialColorHex: String?,
    hostIdEditable: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (hostId: String, displayName: String, platform: Platform, notes: String, colorHex: String?) -> Unit,
) {
    var hostId by rememberSaveable(title) { mutableStateOf(initialHostId) }
    var name by rememberSaveable(title) { mutableStateOf(initialDisplayName) }
    var notes by rememberSaveable(title) { mutableStateOf(initialNotes) }
    var platform by rememberSaveable(title, stateSaver = platformSaver) { mutableStateOf(initialPlatform) }
    var selectedColor by rememberSaveable(title) {
        mutableStateOf(if (ADDRESS_BOOK_COLORS.any { it.hex == initialColorHex }) initialColorHex else null)
    }

    LuminaConnectionDialog(
        onDismiss = onDismiss,
        title = title,
        footer = {
            OmarchyButton(
                onClick = { onConfirm(hostId.trim(), name.trim(), platform, notes.trim(), selectedColor) },
                enabled = hostId.isNotBlank(),
                modifier = Modifier.heightIn(min = 48.dp),
                shape = RoundedCornerShape(4.dp),
            ) { Text(stringResource(Res.string.save)) }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            ConnectionFormField(
                autoFocus = true,
                value = hostId,
                onValueChange = { if (hostIdEditable) hostId = it },
                label = stringResource(Res.string.ab_device_id),
                singleLine = true,
                enabled = hostIdEditable,
                modifier = Modifier.fillMaxWidth(),
            )
            ConnectionFormField(
                value = name,
                onValueChange = { name = it },
                label = stringResource(Res.string.ab_display_name),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            ConnectionFormField(
                value = notes,
                onValueChange = { notes = it },
                label = stringResource(Res.string.ab_notes_optional),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                Text(
                    stringResource(Res.string.ab_platform),
                    style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    Modifier.selectableGroup(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Platform.entries.forEach { p ->
                        com.lumina.ui.components.settings.SettingsChoice(
                            selected = p == platform,
                            onClick = { platform = p },
                            modifier = Modifier.border(
                                1.dp,
                                if (p ==
                                    platform
                                ) {
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
                                } else {
                                    MaterialTheme.colorScheme.outlineVariant
                                },
                                RoundedCornerShape(4.dp),
                            ),
                        ) {
                            Text(friendlyPlatformLabel(p).asString(), style = MaterialTheme.typography.labelLarge.copy(fontSize = 12.sp))
                        }
                    }
                }
            }
        }
    }
}

/** Parses a `#RRGGBB` / `#AARRGGBB` hex string to a Compose [Color]; null on malformed input. */
private fun parseHexColor(hex: String): Color? {
    val normalized = hex.removePrefix("#")
    val value = normalized.toLongOrNull(16) ?: return null
    return Color(if (normalized.length == 6) (0xFF000000L or value) else value)
}
