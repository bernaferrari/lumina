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
import com.luminaflex.ui.components.OmarchyButton
import com.luminaflex.ui.components.OmarchyTextButton
import com.luminaflex.ui.platform.homeShareLinkLabel
import com.luminaflex.ui.platform.supportsHostMode
import com.luminaflex.ui.res.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun MobileWelcome(onConnect: () -> Unit, onShare: () -> Unit, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
            Column(Modifier.widthIn(max = 640.dp).fillMaxSize().padding(horizontal = 24.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    LuminaBrandMark(color = MaterialTheme.colorScheme.primary, modifier = Modifier.size(28.dp))
                    Text("LuminaFlex", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f).padding(start = 10.dp))
                    OmarchyTextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(Res.string.ux_explore))
                    }
                }
                Column(
                    Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(vertical = 32.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(stringResource(Res.string.ux_welcome_title), style = MaterialTheme.typography.headlineLarge)
                    Text(
                        stringResource(Res.string.ux_welcome_body),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    WelcomeFeature(
                        OmarchyHomeIcons.Computer,
                        stringResource(Res.string.ux_pair_once),
                        stringResource(Res.string.ux_pair_once_body),
                    )
                    WelcomeFeature(
                        Icons.Rounded.TouchApp,
                        stringResource(Res.string.ux_control_title),
                        stringResource(Res.string.ux_control_body),
                    )
                }
                OmarchyButton(
                    onClick = onConnect,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                    shape = MaterialTheme.shapes.small,
                ) {
                    Icon(OmarchyHomeIcons.Add, null)
                    Spacer(Modifier.width(10.dp))
                    Text(stringResource(Res.string.ux_add_computer))
                }
                if (supportsHostMode) {
                    OmarchyTextButton(onClick = onShare, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(homeShareLinkLabel().removeSuffix("…"))
                    }
                } else {
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }
}

@Composable
private fun WelcomeFeature(icon: ImageVector, title: String, body: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 3.dp).size(24.dp))
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(body, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
