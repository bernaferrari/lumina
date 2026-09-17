package com.luminaflex.ui.components.home

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContactPage
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import com.luminaflex.ui.components.LuminaBrandMark
import com.luminaflex.ui.platform.prefersSettingsDialog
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
    scrollBehavior: TopAppBarScrollBehavior,
    modifier: Modifier = Modifier,
) {
    if (prefersSettingsDialog) {
        TopAppBar(
            modifier = modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.size(42.dp),
                    ) {
                        LuminaBrandMark(
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(9.dp),
                        )
                    }
                    Column(modifier = Modifier.padding(start = 12.dp)) {
                        Text(
                            text = "LuminaFlex",
                            style = MaterialTheme.typography.titleLarge,
                        )
                        if (statusMessage.isNotBlank()) {
                            Text(
                                text = statusMessage,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            },
            actions = {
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
                containerColor = MaterialTheme.colorScheme.background.copy(alpha = 0.82f),
                scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.96f),
            ),
        )
        return
    }

    TopAppBar(
        modifier = modifier.padding(horizontal = 12.dp, vertical = 4.dp),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.size(42.dp),
                ) {
                    LuminaBrandMark(
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(9.dp),
                    )
                }
                Column(modifier = Modifier.padding(start = 12.dp)) {
                Text(
                    text = "Lumina",
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    text = "Your computers, within reach",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                }
            }
        },
        actions = {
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
            containerColor = MaterialTheme.colorScheme.background.copy(alpha = 0.85f),
            scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.95f),
        ),
    )
}
