package com.luminaflex.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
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

    Surface(
        modifier = modifier.padding(top = 12.dp),
        shape = RectangleShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.18f)),
    ) {
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(0.dp)) {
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
                        text = "Connect by address",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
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
                Column(Modifier.padding(top = 8.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    LuminaManualConnectCard(onConnect = onManualConnect)
                    HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f))
                    LuminaSimpleStatusCard(
                        tailscaleActive = tailscaleActive,
                        onConnectFromAnywhere = onConnectFromAnywhere,
                    )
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
