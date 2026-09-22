package com.luminaflex.ui.components.home

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.ui.components.OmarchyOutlinedButton
import com.luminaflex.ui.components.OmarchyTextButton
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

/** Discovery stays in context; an empty scan never looks like a dismissed action. */
@Composable
internal fun NearbyComputerResults(
    hosts: List<RemoteHost>,
    discovering: Boolean,
    error: String?,
    onRetry: () -> Unit,
    onSelect: (String) -> Unit,
    onAddress: () -> Unit,
    onHelp: () -> Unit,
) {
    Text(
        stringResource(Res.string.nearby_scope_help),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(4.dp),
        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (discovering) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
            } else {
                Icon(if (error != null) Icons.Rounded.ErrorOutline else Icons.Rounded.Radar, null)
            }
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    stringResource(
                        when {
                            discovering -> Res.string.nearby_searching_title
                            error != null -> Res.string.nearby_error_title
                            hosts.isEmpty() -> Res.string.nearby_empty_title
                            else -> Res.string.nearby_results_title
                        },
                    ),
                    style = MaterialTheme.typography.titleSmall,
                )
                if (!discovering && (error != null || hosts.isEmpty())) {
                    Text(
                        error ?: stringResource(Res.string.nearby_empty_help),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
    hosts.forEach { host ->
        Surface(
            onClick = { onSelect(host.id) },
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(4.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)),
        ) {
            Row(
                Modifier.padding(14.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.Computer, null, tint = MaterialTheme.colorScheme.primary)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(host.displayName, style = MaterialTheme.typography.titleSmall)
                    host.address?.let {
                        Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Icon(Icons.Rounded.ChevronRight, null)
            }
        }
    }
    OmarchyOutlinedButton(
        onClick = onRetry,
        enabled = !discovering,
        shape = RoundedCornerShape(4.dp),
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
    ) { Text(stringResource(Res.string.nearby_search_again)) }
    OmarchyTextButton(onClick = onAddress, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(stringResource(Res.string.nearby_use_address))
    }
    OmarchyTextButton(onClick = onHelp, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(stringResource(Res.string.ux_setup_help_action))
    }
}
