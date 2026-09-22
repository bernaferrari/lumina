package com.luminaflex.ui.components.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.components.OmarchyButton
import com.luminaflex.ui.components.OmarchyTextButton
import com.luminaflex.ui.platform.homeShareLinkLabel
import com.luminaflex.ui.platform.supportsHostMode
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

/** Empty state offers a task, not a dashboard of protocols. */
@Composable
internal fun DesktopEmptyHome(
    onAddComputer: () -> Unit,
    onShareComputer: () -> Unit,
    modifier: Modifier = Modifier,
    discovering: Boolean = false,
    statusMessage: String = "",
    error: String? = null,
) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 560.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            Icon(Icons.Rounded.Computer, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(48.dp))
            Text(stringResource(Res.string.ux_home_empty), style = MaterialTheme.typography.headlineMedium)
            Text(
                stringResource(Res.string.ux_home_empty_body),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (discovering) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    Text(stringResource(Res.string.ux_searching), style = MaterialTheme.typography.bodyLarge)
                }
            } else if (error != null) {
                Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyLarge)
                Text(stringResource(Res.string.ux_connection_help), style = MaterialTheme.typography.bodyMedium)
            } else if (statusMessage.isNotBlank()) {
                Text(statusMessage, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            OmarchyButton(
                onClick = onAddComputer,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
            ) {
                Icon(Icons.Rounded.Add, null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(Res.string.ux_add_computer))
            }
            if (supportsHostMode) {
                OmarchyTextButton(onClick = onShareComputer, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(homeShareLinkLabel().removeSuffix("…"))
                }
            }
        }
    }
}
