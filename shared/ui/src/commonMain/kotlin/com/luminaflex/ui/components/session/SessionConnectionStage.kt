package com.luminaflex.ui.components.session

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.ConnectionStatus
import com.luminaflex.ui.components.OmarchyTextButton

/** A connection has no desktop controls until there is a session to control. */
@Composable
internal fun SessionConnectionStage(
    status: ConnectionStatus,
    awaitingAuthentication: Boolean,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Column(
            Modifier.widthIn(max = 360.dp).padding(24.dp).semantics { liveRegion = LiveRegionMode.Polite },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Icon(Icons.Rounded.DesktopWindows, null, Modifier.size(32.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                when {
                    awaitingAuthentication -> "Waiting for sign-in"
                    status == ConnectionStatus.RECONNECTING -> "Reconnecting…"
                    status == ConnectionStatus.DISCONNECTED -> "Session ended"
                    else -> "Connecting…"
                },
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
            )
            if (!awaitingAuthentication) {
                Text(
                    if (status ==
                        ConnectionStatus.DISCONNECTED
                    ) {
                        "Return to your computers to connect again."
                    } else {
                        "Your desktop will appear here when it’s ready."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
                if (status != ConnectionStatus.DISCONNECTED) {
                    LinearProgressIndicator(Modifier.width(120.dp).height(2.dp))
                }
                OmarchyTextButton(onClick = onCancel) {
                    Text(
                        if (status ==
                            ConnectionStatus.DISCONNECTED
                        ) {
                            "Back to computers"
                        } else {
                            "Cancel connection"
                        },
                    )
                }
            }
        }
    }
}
