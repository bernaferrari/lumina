package com.luminaflex.ui.components.home

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContactPage
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.key.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.components.LuminaBrandMark
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

/**
 * Collapsing home top bar: device-list title, live status line, and the
 * address-book + settings actions. Extracted from [com.luminaflex.ui.screens.HomeScreen].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HomeTopAppBar(
    statusMessage: String,
    onOpenAddressBook: () -> Unit,
    onOpenSettings: () -> Unit,
    onSearch: (() -> Unit)?,
    scrollBehavior: TopAppBarScrollBehavior,
    modifier: Modifier = Modifier,
) {
    TopAppBar(
        modifier = modifier.padding(horizontal = 8.dp).onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyDown && event.key == Key.K && (event.isMetaPressed || event.isCtrlPressed) && onSearch != null) {
                onSearch()
                true
            } else false
        },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LuminaBrandMark(color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
                Column(modifier = Modifier.padding(start = 10.dp)) {
                    Text(stringResource(Res.string.ux_computers), style = MaterialTheme.typography.titleMedium)
                    if (statusMessage.isNotBlank()) {
                        Text(statusMessage, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
        actions = {
            if (onSearch != null) {
                IconButton(onClick = onSearch, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Rounded.Search, contentDescription = stringResource(Res.string.home_search_computers))
                }
            }
            IconButton(onClick = onOpenAddressBook, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Rounded.ContactPage, contentDescription = stringResource(Res.string.home_address_book_cd))
            }
            IconButton(onClick = onOpenSettings, modifier = Modifier.size(48.dp)) {
                Icon(Icons.Rounded.Settings, contentDescription = stringResource(Res.string.home_settings_cd))
            }
        },
        scrollBehavior = scrollBehavior,
        colors =
        TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.background,
            scrolledContainerColor = MaterialTheme.colorScheme.background,
        ),
    )
}
