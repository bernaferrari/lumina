package com.luminaflex.ui.components.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.components.LuminaLoadingIndicator
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

/**
 * Bottom connect / add stack: add Windows PC, add VNC computer, and the discover
 * ("Find my devices") action. Extracted from [com.luminaflex.ui.screens.HomeScreen].
 */
@Composable
internal fun HomeFloatingActions(
    isDiscovering: Boolean,
    onAddRdp: () -> Unit,
    onAddVnc: () -> Unit,
    onDiscover: () -> Unit,
    onAddOmarchy: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    if (!com.luminaflex.ui.platform.prefersSettingsDialog) {
        ExtendedFloatingActionButton(
            onClick = onAddOmarchy,
            icon = { Icon(Icons.Rounded.Add, null) },
            text = { Text("Add computer") },
            modifier = modifier,
        )
        return
    }
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        FloatingActionButton(
            onClick = onAddRdp,
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        ) {
            Icon(Icons.Rounded.Add, contentDescription = stringResource(Res.string.home_add_windows_cd))
        }
        FloatingActionButton(
            onClick = onAddVnc,
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ) {
            Icon(Icons.Rounded.Add, contentDescription = stringResource(Res.string.home_add_vnc_cd))
        }
        ExtendedFloatingActionButton(
            onClick = onDiscover,
            icon = {
                if (isDiscovering) {
                    LuminaLoadingIndicator(
                        size = 24.dp,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                } else {
                    Icon(Icons.Rounded.Radar, contentDescription = stringResource(Res.string.home_find_devices_cd))
                }
            },
            text = { Text(if (isDiscovering) stringResource(Res.string.home_searching) else stringResource(Res.string.home_find_devices)) },
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        )
    }
}
