package com.luminaflex.ui.components.home

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.luminaflex.ui.components.LuminaBrandMark

@Composable
internal fun MobileWelcome(onConnect: () -> Unit, onShare: () -> Unit, onDismiss: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 24.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                LuminaBrandMark(color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
                Text("Lumina", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f).padding(start = 10.dp))
                TextButton(onClick = onDismiss) { Text("Explore first") }
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 24.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                Surface(color = MaterialTheme.colorScheme.primaryContainer, shape = MaterialTheme.shapes.extraLarge) {
                    Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        Icon(Icons.Rounded.DesktopWindows, null, Modifier.size(48.dp))
                        Text("A little closer\nto your desktop.", style = MaterialTheme.typography.headlineLarge)
                        Text("Your Omarchy, made for the palm of your hand.", style = MaterialTheme.typography.bodyLarge)
                    }
                }
                WelcomeFeature(Icons.Rounded.TouchApp, "Touch feels at home", "Tap a workspace. Find a window. Reach your desktop without opening a stream.")
                WelcomeFeature(Icons.Rounded.Palette, "Familiar by design", "Desktop controls pick up your Omarchy theme and supported menu actions.")
                WelcomeFeature(Icons.Rounded.VpnLock, "Keep your connection close", "Pair once. Connect on your network, or use Tailscale when you’re away.")
            }
            Button(onClick = onConnect, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                Text("Add my computer")
                Spacer(Modifier.width(10.dp))
                Icon(Icons.Rounded.Add, null)
            }
            TextButton(onClick = onShare, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Share this phone instead") }
        }
    }
}

@Composable
private fun WelcomeFeature(icon: ImageVector, title: String, body: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 3.dp).size(24.dp))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
