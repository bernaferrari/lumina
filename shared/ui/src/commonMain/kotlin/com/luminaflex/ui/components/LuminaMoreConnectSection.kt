package com.luminaflex.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp

@Composable
fun LuminaMoreConnectSection(
    expandedByDefault: Boolean,
    tailscaleActive: Boolean,
    onConnectFromAnywhere: () -> Unit,
    onManualConnect: (String) -> Unit,
    showRelay: Boolean,
    relayIsHosting: Boolean,
    relayDeviceId: String?,
    relayDevicePassword: String?,
    onRelayConnect: (String, String) -> Unit,
    modifier: Modifier = Modifier,
    /** When false, relay UI is shown elsewhere (e.g. promoted on home). */
    showRelayInSection: Boolean = true,
    relayUrlDraft: String = "",
    onRelayUrlDraftChange: ((String) -> Unit)? = null,
    onApplyRelayUrl: (() -> Unit)? = null,
) {
    var expanded by rememberSaveable { mutableStateOf(expandedByDefault) }

    LuminaExpressiveSurface(modifier = modifier) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .semantics {
                        stateDescription = if (expanded) "Expanded" else "Collapsed"
                    }.clickable(role = Role.Button) { expanded = !expanded }
                    .padding(vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "More ways to connect",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "Only if your device isn't showing up above.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "Hide options" else "Show options",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            AnimatedVisibility(
                visible = expanded,
                enter = expandVertically(),
                exit = shrinkVertically(),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    LuminaSimpleStatusCard(
                        tailscaleActive = tailscaleActive,
                        onConnectFromAnywhere = onConnectFromAnywhere,
                    )
                    LuminaManualConnectCard(onConnect = onManualConnect)
                    if (!showRelay && onRelayUrlDraftChange != null && onApplyRelayUrl != null) {
                        LuminaRelayUrlCard(
                            relayUrlDraft = relayUrlDraft,
                            onRelayUrlDraftChange = onRelayUrlDraftChange,
                            onApply = onApplyRelayUrl,
                        )
                    }

                    if (showRelay && showRelayInSection) {
                        LuminaRelayConnectCard(
                            isHosting = relayIsHosting,
                            myDeviceId = relayDeviceId,
                            myDevicePassword = relayDevicePassword,
                            onConnect = onRelayConnect,
                        )
                    }
                }
            }
        }
    }
}
