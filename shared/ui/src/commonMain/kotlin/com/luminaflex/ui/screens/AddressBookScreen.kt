package com.luminaflex.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Lan
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.Platform
import com.luminaflex.domain.model.SavedHost
import com.luminaflex.ui.components.LuminaExpressiveDialog
import com.luminaflex.ui.res.*
import com.luminaflex.ui.viewmodel.HomeSideEffect
import com.luminaflex.ui.viewmodel.HomeViewModel
import com.luminaflex.ui.viewmodel.friendlyPlatformLabel
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject

/** Accent colors offered when creating/editing an address-book entry. */
private val ADDRESS_BOOK_COLORS =
    listOf(
        "#3B82F6", // blue
        "#10B981", // green
        "#F59E0B", // amber
        "#EF4444", // red
        "#8B5CF6", // violet
        "#06B6D4", // cyan
    )

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AddressBookScreen(onBack: () -> Unit, onHostSelected: (String) -> Unit, viewModel: HomeViewModel = koinInject()) {
    val state by viewModel.container.stateFlow.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    var showAddDialog by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<SavedHost?>(null) }
    var pendingDelete by remember { mutableStateOf<SavedHost?>(null) }

    LaunchedEffect(viewModel) {
        viewModel.container.sideEffectFlow.collect { effect ->
            when (effect) {
                is HomeSideEffect.NavigateToSession -> onHostSelected(effect.hostId)
                is HomeSideEffect.ShowMessage -> snackbarHostState.showSnackbar(effect.message)
                is HomeSideEffect.CopyConfigYaml -> Unit
            }
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text(stringResource(Res.string.address_book_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(Res.string.ab_back_cd))
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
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
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding =
                androidx.compose.foundation.layout.PaddingValues(
                    start = 16.dp,
                    end = 16.dp,
                    top = 8.dp,
                    bottom = 96.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(hosts, key = { it.id }) { host ->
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
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 2.dp,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier =
                Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(accent.copy(alpha = 0.18f))
                    .border(1.dp, accent.copy(alpha = 0.5f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = (host.displayName.firstOrNull() ?: '?').uppercaseChar().toString(),
                    style = MaterialTheme.typography.titleMedium,
                    color = accent,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = host.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = friendlyPlatformLabel(host.platform),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (host.notes.isNotBlank()) {
                    Text(
                        text = host.notes,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = host.hostId,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                )
            }
            IconButton(onClick = onEdit) {
                Icon(Icons.Rounded.Edit, contentDescription = stringResource(Res.string.ab_edit_cd))
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Rounded.Delete, contentDescription = stringResource(Res.string.ab_delete_cd))
            }
            Spacer(Modifier.width(4.dp))
            FilledTonalButton(onClick = onConnect) { Text(stringResource(Res.string.connect)) }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun AddressBookEntryDialog(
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
        mutableStateOf(if (initialColorHex != null && initialColorHex in ADDRESS_BOOK_COLORS) initialColorHex else null)
    }

    LuminaExpressiveDialog(
        visible = true,
        onDismiss = onDismiss,
        title = title,
        confirmLabel = stringResource(Res.string.save),
        confirmEnabled = hostId.trim().isNotEmpty(),
        onConfirm = {
            onConfirm(hostId.trim(), name.trim(), platform, notes.trim(), selectedColor)
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(
                value = hostId,
                onValueChange = { if (hostIdEditable) hostId = it },
                label = { Text(stringResource(Res.string.ab_device_id)) },
                singleLine = true,
                enabled = hostIdEditable,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(Res.string.ab_display_name)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = notes,
                onValueChange = { notes = it },
                label = { Text(stringResource(Res.string.ab_notes_optional)) },
                modifier = Modifier.fillMaxWidth(),
            )
            Text(stringResource(Res.string.ab_platform), style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Platform.entries.forEach { p ->
                    FilterChip(
                        selected = p == platform,
                        onClick = { platform = p },
                        label = { Text(friendlyPlatformLabel(p)) },
                    )
                }
            }
            Text(stringResource(Res.string.ab_accent_color), style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                ADDRESS_BOOK_COLORS.forEach { hex ->
                    val color = parseHexColor(hex) ?: MaterialTheme.colorScheme.primary
                    val selected = selectedColor == hex
                    Box(
                        modifier =
                        Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(color)
                            .then(
                                if (selected) {
                                    Modifier.border(2.dp, MaterialTheme.colorScheme.onSurface, CircleShape)
                                } else {
                                    Modifier.clickable { selectedColor = hex }
                                },
                            ),
                    )
                }
                if (selectedColor != null) {
                    Text(
                        "clear",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { selectedColor = null }.padding(start = 4.dp),
                    )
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
