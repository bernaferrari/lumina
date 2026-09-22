package com.luminaflex.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.Platform
import com.luminaflex.domain.model.SavedHost
import com.luminaflex.ui.components.ConnectionFormField
import com.luminaflex.ui.components.LuminaConnectionDialog
import com.luminaflex.ui.components.LuminaExpressiveDialog
import com.luminaflex.ui.components.OmarchyButton
import com.luminaflex.ui.components.OmarchyDropdownMenu
import com.luminaflex.ui.res.*
import com.luminaflex.ui.viewmodel.HomeViewModel
import com.luminaflex.ui.viewmodel.friendlyPlatformLabel
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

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

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AddressBookScreen(onBack: () -> Unit, viewModel: HomeViewModel = koinInject()) {
    val state by viewModel.container.stateFlow.collectAsState()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    var query by remember { mutableStateOf("") }
    var showAddDialog by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<SavedHost?>(null) }
    var pendingDelete by remember { mutableStateOf<SavedHost?>(null) }

    Scaffold(
        modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(Res.string.ux_manage_computers)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(Res.string.ab_back_cd))
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { showAddDialog = true },
                icon = { Icon(Icons.Rounded.Add, contentDescription = null) },
                text = { Text(stringResource(Res.string.add)) },
            )
        },
    ) { padding ->
        val hosts = state.addressBook
        if (hosts.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(padding).padding(32.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(
                    Icons.Rounded.Lan,
                    contentDescription = null,
                    modifier = Modifier.size(56.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(16.dp))
                Text(
                    stringResource(Res.string.ab_no_saved),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(Res.string.ab_no_saved_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
                LazyColumn(
                    modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
                    contentPadding =
                    androidx.compose.foundation.layout.PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 8.dp,
                        bottom = 96.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            label = { Text("Find a computer") },
                            shape = RoundedCornerShape(4.dp),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        )
                    }
                    val matchingHosts = hosts.filter {
                        query.isBlank() || it.displayName.contains(query, true) || it.notes.contains(query, true)
                    }
                    if (matchingHosts.isEmpty()) {
                        item {
                            Text(
                                "No computers match your search.",
                                modifier = Modifier.padding(16.dp),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    items(matchingHosts, key = { it.id }) { host ->
                        SavedHostRow(
                            host = host,
                            onConnect = { viewModel.connectToSavedHost(host) },
                            onEdit = { editing = host },
                            onDelete = { pendingDelete = host },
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
            onDismiss = { editing = null },
            onConfirm = { _, name, platform, notes, color ->
                viewModel.updateSavedHost(
                    host.copy(displayName = name, platform = platform, notes = notes, colorHex = color),
                )
                editing = null
            },
        )
    }

    pendingDelete?.let { host ->
        LuminaExpressiveDialog(
            visible = true,
            onDismiss = { pendingDelete = null },
            title = stringResource(Res.string.ab_remove_title, host.displayName),
            confirmLabel = stringResource(Res.string.remove),
            onConfirm = {
                viewModel.removeFromAddressBook(host.id)
                pendingDelete = null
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

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SavedHostRow(host: SavedHost, onConnect: () -> Unit, onEdit: () -> Unit, onDelete: () -> Unit) {
    val accent = host.colorHex?.let(::parseHexColor) ?: MaterialTheme.colorScheme.primary
    var menuOpen by remember { mutableStateOf(false) }
    Surface(
        onClick = onConnect,
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(color = accent.copy(alpha = 0.15f), shape = RoundedCornerShape(4.dp), modifier = Modifier.size(40.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    Text((host.displayName.firstOrNull() ?: '?').uppercaseChar().toString(), style = MaterialTheme.typography.titleLarge)
                }
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(host.displayName, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    friendlyPlatformLabel(host.platform),
                    style = MaterialTheme.typography.bodyMedium,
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
                IconButton(onClick = { menuOpen = true }) { Icon(Icons.Rounded.MoreVert, "Options for ${host.displayName}") }
                OmarchyDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(text = { Text("Edit computer") }, onClick = {
                        menuOpen = false
                        onEdit()
                    })
                    DropdownMenuItem(text = { Text("Remove from library") }, onClick = {
                        menuOpen = false
                        onDelete()
                    })
                }
            }
        }
    }
}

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
    var hostId by remember(title) { mutableStateOf(initialHostId) }
    var name by remember(title) { mutableStateOf(initialDisplayName) }
    var notes by remember(title) { mutableStateOf(initialNotes) }
    var platform by remember(title) { mutableStateOf(initialPlatform) }
    var selectedColor by remember(title) {
        mutableStateOf(if (ADDRESS_BOOK_COLORS.any { it.hex == initialColorHex }) initialColorHex else null)
    }

    LuminaConnectionDialog(
        onDismiss = onDismiss,
        title = title,
        footer = {
            OmarchyButton(
                onClick = { onConfirm(hostId.trim(), name.trim(), platform, notes.trim(), selectedColor) },
                enabled = hostId.isNotBlank(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                shape = RoundedCornerShape(4.dp),
            ) { Text(stringResource(Res.string.save)) }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            ConnectionFormField(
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
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(Res.string.ab_platform), style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Platform.entries.forEach { p ->
                        FilterChip(
                            selected = p == platform,
                            onClick = { platform = p },
                            label = { Text(friendlyPlatformLabel(p)) },
                        )
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(Res.string.ab_accent_color), style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    AddressBookColorSwatch(
                        label = "Automatic",
                        color = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        selected = selectedColor == null,
                        onClick = { selectedColor = null },
                    )
                    ADDRESS_BOOK_COLORS.forEach { choice ->
                        AddressBookColorSwatch(
                            label = choice.name,
                            color = parseHexColor(choice.hex) ?: MaterialTheme.colorScheme.primary,
                            contentColor = Color.White,
                            selected = selectedColor == choice.hex,
                            onClick = { selectedColor = choice.hex },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AddressBookColorSwatch(label: String, color: Color, contentColor: Color, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier =
        Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(color)
            .border(
                width = if (selected) 3.dp else 1.dp,
                color = if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.outlineVariant,
                shape = RoundedCornerShape(4.dp),
            ).semantics { contentDescription = label }
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (selected) {
            Icon(Icons.Rounded.Check, contentDescription = null, tint = contentColor, modifier = Modifier.size(20.dp))
        }
    }
}

/** Parses a `#RRGGBB` / `#AARRGGBB` hex string to a Compose [Color]; null on malformed input. */
private fun parseHexColor(hex: String): Color? {
    val normalized = hex.removePrefix("#")
    val value = normalized.toLongOrNull(16) ?: return null
    return Color(if (normalized.length == 6) (0xFF000000L or value) else value)
}
