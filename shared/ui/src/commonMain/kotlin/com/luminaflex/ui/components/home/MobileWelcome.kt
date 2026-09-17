package com.luminaflex.ui.components.home

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.components.LuminaBrandMark

@Composable
internal fun MobileWelcome(onConnect: () -> Unit, onShare: () -> Unit, onDismiss: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 20.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                LuminaBrandMark(color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
                Text("LUMINA / START", style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f).padding(start = 10.dp))
                TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("SKIP") }
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 20.dp)) {
                Column(
                    Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant).padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Rounded.DesktopWindows, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
                        Text("REMOTE DESKTOP", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    }
                    Text("Your desktop,\nwithin reach.", style = MaterialTheme.typography.headlineLarge)
                    Text(
                        "Connect to Omarchy and control workspaces, windows, and actions without opening a video stream.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                WelcomeFeature(
                    Icons.Rounded.TouchApp,
                    "Touch controls",
                    "Swipe workspaces. Tap a window. Use the menu from one compact surface.",
                )
                WelcomeFeature(
                    Icons.Rounded.Palette,
                    "Host theme",
                    "The companion surface follows the colors and labels already on your desktop.",
                )
                WelcomeFeature(Icons.Rounded.VpnLock, "Pair once", "Connect locally, or use Tailscale when you’re away.")
            }
            Button(onClick = onConnect, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp), shape = RectangleShape) {
                Text("ADD COMPUTER")
                Spacer(Modifier.width(10.dp))
                Icon(Icons.Rounded.Add, null)
            }
            TextButton(onClick = onShare, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Share this phone instead") }
        }
    }
}

@Composable
private fun WelcomeFeature(icon: ImageVector, title: String, body: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 3.dp).size(24.dp))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
