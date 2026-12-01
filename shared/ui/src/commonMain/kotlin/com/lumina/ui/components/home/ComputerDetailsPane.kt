package com.lumina.ui.components.home

import androidx.compose.material3.ButtonDefaults
import com.lumina.ui.theme.LuminaIconSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lumina.domain.model.DiscoverySighting
import com.lumina.domain.model.HostOnlineStatus
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.TransportPreference
import com.lumina.domain.model.userLabel
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyOutlinedButton
import com.lumina.ui.res.*
import com.lumina.ui.text.asString
import com.lumina.ui.viewmodel.friendlyPlatformLabel
import org.jetbrains.compose.resources.stringResource

/**
 * Home's second pane on tablets: the selected computer, how it is reached, the security code it
 * was paired with, when it last connected, and the two ways in. Below, the computers used most
 * recently, one tap from their own details.
 */
@Composable
internal fun ComputerDetailsPane(
    host: RemoteHost,
    status: HostOnlineStatus?,
    lastConnectedAt: Map<String, Long>,
    recent: List<RemoteHost>,
    transport: TransportPreference,
    onConnect: () -> Unit,
    onOpenCompanion: (() -> Unit)?,
    onSelect: (RemoteHost) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val available = host.presence.discoverySighting == DiscoverySighting.MDNS || host.online || status?.online == true
    Column(
        modifier
            .verticalScroll(rememberScrollState())
            .padding(top = 48.dp, bottom = 40.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        DetailsCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Box(
                    Modifier.size(56.dp)
                        .background(colors.primary.copy(alpha = 0.10f), HomeGroupShape)
                        .border(1.dp, colors.primary.copy(alpha = 0.35f), HomeGroupShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(host.homeDeviceIcon(), null, Modifier.size(LuminaIconSize.Hero), tint = colors.primary)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        com.lumina.ui.text.computerDisplayName(host.displayName),
                        style = MaterialTheme.typography.headlineMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        stringResource(
                            Res.string.home_value_pair,
                            friendlyPlatformLabel(host).asString(),
                            homeConnectionPathLabel(host, available),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.size(20.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OmarchyButton(onClick = onConnect, modifier = Modifier.heightIn(min = 48.dp)) {
                    Icon(OmarchyHomeIcons.Forward, null, Modifier.size(LuminaIconSize.Small))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(stringResource(Res.string.connect))
                }
                if (onOpenCompanion != null) {
                    OmarchyOutlinedButton(onClick = onOpenCompanion, modifier = Modifier.heightIn(min = 48.dp)) {
                        Icon(OmarchyHomeIcons.Remote, null, Modifier.size(LuminaIconSize.Small))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text(stringResource(Res.string.home_details_controls))
                    }
                }
            }
            if (onOpenCompanion != null) {
                Text(
                    stringResource(Res.string.home_details_controls_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(top = 10.dp),
                )
            }
        }
        DetailsCard {
            val address = host.address?.let { "$it:${host.port}" }
            if (address != null) Fact(stringResource(Res.string.home_details_address), address)
            Fact(stringResource(Res.string.home_details_reached), homeConnectionPathLabel(host, available))
            Fact(stringResource(Res.string.ui_connection_6512ee), transport.userLabel())
            pairedSecurityCode(host.id)?.let { Fact(stringResource(Res.string.home_details_security_code), it, mono = true) }
            Fact(
                stringResource(Res.string.home_details_last_connected),
                lastConnectedAt[host.id]?.let { localizedLastSeenLabel(it) } ?: stringResource(Res.string.home_details_never),
                last = true,
            )
        }
        if (recent.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    stringResource(Res.string.home_details_recent),
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.onSurfaceVariant,
                )
                DetailsCard(padded = false) {
                    recent.forEachIndexed { index, other ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { onSelect(other) }
                                .background(
                                    if (other.id ==
                                        host.id
                                    ) {
                                        colors.primary.copy(alpha = 0.08f)
                                    } else {
                                        colors.surface.copy(alpha = 0f)
                                    },
                                )
                                .padding(horizontal = 20.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Icon(other.homeDeviceIcon(), null, Modifier.size(LuminaIconSize.Medium), tint = colors.onSurfaceVariant)
                            Text(
                                com.lumina.ui.text.computerDisplayName(other.displayName),
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            lastConnectedAt[other.id]?.let {
                                Text(
                                    localizedLastSeenLabel(it),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }
                        if (index < recent.lastIndex) HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f))
                    }
                }
            }
        }
    }
}

@Composable
private fun DetailsCard(padded: Boolean = true, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth()
            .background(androidx.compose.ui.graphics.lerp(colors.background, colors.surfaceContainerLow, 0.5f), HomeGroupShape)
            .border(1.dp, colors.outlineVariant.copy(alpha = 0.7f), HomeGroupShape)
            .padding(if (padded) 24.dp else 0.dp),
    ) { content() }
}

@Composable
private fun Fact(label: String, value: String, mono: Boolean = false, last: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(160.dp), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        Text(
            value,
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium.copy(letterSpacing = if (mono) 1.sp else 0.sp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    if (!last) HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.4f))
}

/** The code shown when the computer was paired: its pinned identity, grouped for reading. */
internal fun pairedSecurityCode(hostId: String): String? =
    hostId.removePrefix("cert_").takeIf { hostId.startsWith("cert_") && it.length >= 16 }?.let(::formatFingerprint)
