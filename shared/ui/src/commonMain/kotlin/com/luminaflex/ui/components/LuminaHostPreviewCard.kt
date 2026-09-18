package com.luminaflex.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PhoneAndroid
import androidx.compose.material.icons.rounded.PhoneIphone
import androidx.compose.material.icons.rounded.Tablet
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.Platform
import com.luminaflex.domain.model.TransportPreference
import com.luminaflex.domain.model.userLabel
import com.luminaflex.ui.preview.HostPreviewStore
import com.luminaflex.ui.theme.LocalLuminaExpressiveTokens

@Composable
fun LuminaHostPreviewCard(
    hostId: String,
    displayName: String,
    statusLine: String,
    pathLabel: String,
    platform: Platform,
    previewStore: HostPreviewStore,
    onConnect: () -> Unit,
    onOpenCompanion: (() -> Unit)? = null,
    onWake: (() -> Unit)? = null,
    onRename: (() -> Unit)? = null,
    editLabel: String = "Rename",
    onRemove: (() -> Unit)? = null,
    onSetTransport: ((TransportPreference) -> Unit)? = null,
    /** Online status dot: green when online, gray when offline, hidden when null. */
    online: Boolean? = null,
    modifier: Modifier = Modifier,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val tokens = LocalLuminaExpressiveTokens.current
    var preview by remember(hostId) { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(hostId) {
        preview = previewStore.loadBitmap(hostId)
    }

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.extraLarge,
        colors =
        CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
    ) {
        Column {
            Box(
                modifier =
                Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 10f)
                    .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)),
            ) {
                if (preview != null) {
                    Image(
                        bitmap = preview!!,
                        contentDescription = "Screenshot of $displayName",
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop,
                    )
                    Box(
                        modifier =
                        Modifier
                            .fillMaxSize()
                            .background(
                                Brush.verticalGradient(
                                    colors =
                                    listOf(
                                        Color.Transparent,
                                        Color.Black.copy(alpha = 0.55f),
                                    ),
                                    startY = 120f,
                                ),
                            ),
                    )
                } else {
                    Box(
                        modifier =
                        Modifier
                            .fillMaxSize()
                            .background(
                                Brush.linearGradient(
                                    listOf(
                                        tokens.gradientPrimary.copy(alpha = 0.35f),
                                        tokens.gradientSecondary.copy(alpha = 0.25f),
                                        MaterialTheme.colorScheme.surfaceContainerHigh,
                                    ),
                                ),
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = platformIcon(platform),
                            contentDescription = null,
                            modifier = Modifier.size(64.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                        )
                    }
                }

                Row(
                    modifier =
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    online?.let { OnlineStatusDot(online = it) }
                    Column {
                        Text(
                            text = displayName,
                            style = MaterialTheme.typography.titleLarge,
                            color = if (preview != null) Color.White else MaterialTheme.colorScheme.onSurface,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = statusLine,
                            style = MaterialTheme.typography.bodySmall,
                            color =
                            if (preview != null) {
                                Color.White.copy(alpha = 0.85f)
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }

                LuminaPathChip(
                    label = pathLabel,
                    highlighted = true,
                    modifier =
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(12.dp),
                )
                if (onRename != null || onRemove != null || onSetTransport != null || onOpenCompanion != null) {
                    Box(modifier = Modifier.align(Alignment.TopStart).padding(8.dp)) {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(
                                Icons.Rounded.MoreVert,
                                contentDescription = "Computer options",
                                tint = if (preview != null) Color.White else MaterialTheme.colorScheme.onSurface,
                            )
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            onOpenCompanion?.let { openCompanion ->
                                DropdownMenuItem(
                                    text = { Text("Open companion") },
                                    onClick = {
                                        menuOpen = false
                                        openCompanion()
                                    },
                                )
                            }
                            onRename?.let {
                                DropdownMenuItem(
                                    text = { Text(editLabel) },
                                    onClick = {
                                        menuOpen = false
                                        it()
                                    },
                                )
                            }
                            onRemove?.let {
                                DropdownMenuItem(
                                    text = { Text("Remove from My computers") },
                                    onClick = {
                                        menuOpen = false
                                        it()
                                    },
                                )
                            }
                            onSetTransport?.let { setTransport ->
                                TransportPreference.entries.forEach { pref ->
                                    DropdownMenuItem(
                                        text = { Text("Transport: ${pref.userLabel()}") },
                                        onClick = {
                                            menuOpen = false
                                            setTransport(pref)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                Text(
                    text = if (preview != null) "Pick up where you left off" else "Ready to connect",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(10.dp))
                if (onWake != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        OutlinedButton(
                            onClick = onWake,
                            modifier = Modifier.weight(1f),
                            shape = MaterialTheme.shapes.large,
                        ) {
                            Text("Wake", style = MaterialTheme.typography.labelLarge)
                        }
                        Button(
                            onClick = onConnect,
                            modifier = Modifier.weight(1f),
                            shape = MaterialTheme.shapes.large,
                            colors =
                            ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary,
                            ),
                        ) {
                            Text("Open", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                } else {
                    Button(
                        onClick = onConnect,
                        modifier = Modifier.fillMaxWidth(),
                        shape = MaterialTheme.shapes.large,
                        colors =
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        ),
                    ) {
                        Text("Open", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}

private fun platformIcon(platform: Platform): ImageVector = when (platform) {
    Platform.ANDROID -> Icons.Rounded.PhoneAndroid
    Platform.IOS -> Icons.Rounded.PhoneIphone
    Platform.WEB -> Icons.Rounded.Tablet
    Platform.WINDOWS, Platform.MACOS, Platform.LINUX -> Icons.Rounded.Computer
}

/** Subtle 8dp presence indicator pinned next to the host name. */
@Composable
private fun OnlineStatusDot(online: Boolean) {
    Box(
        modifier =
        Modifier
            .size(8.dp)
            .clip(CircleShape)
            .background(if (online) OnlineColor else OfflineColor),
    )
}

private val OnlineColor = Color(0xFF34C759)
private val OfflineColor = Color(0xFF8E8E93)
