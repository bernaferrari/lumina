package com.luminaflex.ui.components.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.domain.model.TransportType
import com.luminaflex.ui.components.LuminaConnectionDialog
import com.luminaflex.ui.components.OmarchyTextButton
import com.luminaflex.ui.components.omarchyTextFieldColors
import com.luminaflex.ui.res.*
import com.luminaflex.ui.viewmodel.friendlyPlatformLabel
import org.jetbrains.compose.resources.stringResource

/** Actual saved/discovered entries; selecting one invokes its existing connection path. */
internal data class ComputerSearchEntry(val id: String, val name: String, val detail: String, val onConnect: () -> Unit)

internal fun RemoteHost.computerSearchDetail(): String {
    val service = when (capabilities.transport) {
        TransportType.VNC -> "VNC"
        TransportType.RDP -> "RDP"
        else -> "Lumina"
    }
    return listOfNotNull(service, friendlyPlatformLabel(platform), address?.takeIf { it.isNotBlank() }).joinToString(" · ")
}

@Composable
internal fun ComputerSearchDialog(entries: List<ComputerSearchEntry>, onDismiss: () -> Unit, onAdd: () -> Unit) {
    val searchLabel = stringResource(Res.string.home_search_computers)
    var query by remember { mutableStateOf("") }
    var selectedId by remember { mutableStateOf<String?>(null) }
    val words = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    val results = entries.filter { entry -> words.all { word -> "${entry.name} ${entry.detail}".contains(word, ignoreCase = true) } }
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
        OutlinedTextField(
            value = query,
            onValueChange = {
                query = it
                selectedId = null
            },
            modifier = Modifier.fillMaxWidth().focusRequester(focus).semantics {
                contentDescription = searchLabel
            }.onPreviewKeyEvent { event ->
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
            singleLine = true,
            placeholder = { Text(stringResource(Res.string.home_search_placeholder)) },
            leadingIcon = { Icon(Icons.Rounded.Search, null) },
            trailingIcon = if (query.isEmpty()) {
                null
            } else {
                {
                    IconButton(onClick = {
                        query = ""
                        selectedId = null
                        focus.requestFocus()
                    }) {
                        Icon(Icons.Rounded.Close, stringResource(Res.string.home_search_clear))
                    }
                }
            },
            shape = RoundedCornerShape(4.dp),
            colors = omarchyTextFieldColors(),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { results.getOrNull(selectedIndex.takeIf { it >= 0 } ?: 0)?.let(::connect) }),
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
                                MaterialTheme.colorScheme.primary.copy(alpha = .12f).compositeOver(MaterialTheme.colorScheme.surfaceContainerLow)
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
                                Icon(Icons.Rounded.Computer, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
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
                                Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
        }
    }
}
