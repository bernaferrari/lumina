package com.luminaflex.ui.components.session

import com.luminaflex.ui.platform.companionSheetProperties
import androidx.compose.ui.graphics.luminance
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.luminaflex.engine.protocol.DesktopCompanionTheme
import com.luminaflex.engine.protocol.DesktopCompanionPreview

/** An explicitly requested still image; never presented as a live or hidden-window feed. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CompanionPreviewSheet(
    visible: Boolean,
    preview: DesktopCompanionPreview?,
    hostTheme: DesktopCompanionTheme?,
    focusedAddress: String?,
    loading: Boolean,
    available: Boolean,
    error: String?,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (!visible) return
    val colors = companionTheme(hostTheme)
    val image = remember(preview) { preview?.asset?.let(::decodeCompanionPreview) }
    val current = preview?.windowAddress != null && preview.windowAddress == focusedAddress
    MaterialTheme(colorScheme = MaterialTheme.colorScheme.copy(
        surface = colors.background, onSurface = colors.foreground,
        primary = colors.accent, onPrimary = colors.background,
        secondaryContainer = colors.foreground.copy(alpha = 0.12f), onSecondaryContainer = colors.foreground,
    )) {
    ModalBottomSheet(properties = companionSheetProperties(colors.background.luminance() > 0.5f), onDismissRequest = onDismiss, containerColor = colors.background, contentColor = colors.foreground, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Current app", style = MaterialTheme.typography.headlineSmall)
            Text("Still image of the visible screen area. Other windows and overlays may appear.", style = MaterialTheme.typography.bodyMedium)
            when {
                loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                error != null -> Text(error)
                preview?.status == "ready" && !current -> Text("The focused window changed. Refresh for its preview.")
                preview?.status == "ready" && image != null -> Image(image, "Captured visible area of the focused app", Modifier.fillMaxWidth().heightIn(max = 320.dp), contentScale = ContentScale.Fit)
                preview?.status == "unsupported" -> Text("This host cannot capture a preview yet.")
                else -> Text("No preview is available. Refresh to try again.")
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilledTonalButton(onClick = onRefresh, enabled = available && !loading && focusedAddress != null, modifier = Modifier.heightIn(min = 48.dp)) { Text("Refresh image") }
                TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text("Done") }
            }
        }
    }
}
}
