package com.luminaflex.ui.components.session

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.luminaflex.engine.protocol.DesktopCompanionPreview
import com.luminaflex.engine.protocol.DesktopCompanionWindow

/** A persistent desktop viewport. Enlarging never removes the remote below it. */
@Composable
internal fun CompanionPreviewViewport(
    preview: DesktopCompanionPreview?,
    focused: DesktopCompanionWindow?,
    loading: Boolean,
    error: String?,
    available: Boolean,
    expanded: Boolean,
    onRefresh: () -> Unit,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val current = focused != null && preview?.windowAddress == focused.address
    val image = remember(preview) { preview?.asset?.let(::decodeCompanionPreview) }
    var zoom by remember(focused?.address, expanded) { mutableStateOf(1f) }
    var pan by remember(focused?.address, expanded) { mutableStateOf(Offset.Zero) }
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(colors.onSurface.copy(alpha = 0.045f))) {
        Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
            if (current && image != null) {
                Image(image, "Still preview of ${focused?.app}", contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize().pointerInput(expanded, focused?.address) {
                        if (expanded) detectTransformGestures { _, delta, scale, _ ->
                            zoom = (zoom * scale).coerceIn(1f, 4f)
                            val limitX = size.width * (zoom - 1f) / 2f
                            val limitY = size.height * (zoom - 1f) / 2f
                            pan = Offset((pan.x + delta.x).coerceIn(-limitX, limitX), (pan.y + delta.y).coerceIn(-limitY, limitY))
                        } else detectTapGestures(onTap = { onExpand() })
                    }.graphicsLayer { scaleX = zoom; scaleY = zoom; translationX = pan.x; translationY = pan.y })
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Icon(Icons.Rounded.DesktopWindows, null, Modifier.size(24.dp), tint = colors.primary)
                    Text(when {
                        loading -> "Looking at your desktop…"
                        !available -> "Controls without video"
                        error != null -> "Preview unavailable · retry below"
                        else -> "Your current app appears here"
                    }, style = MaterialTheme.typography.bodySmall)
                }
            }
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp).align(Alignment.BottomCenter))
            if (expanded && current && image != null) {
                Surface(Modifier.align(Alignment.TopEnd).padding(8.dp), shape = RoundedCornerShape(12.dp), color = colors.surface) {
                    Row {
                        IconButton(onClick = { zoom = (zoom - 0.5f).coerceAtLeast(1f); pan = Offset.Zero }, enabled = zoom > 1f) { Icon(Icons.Rounded.Remove, "Zoom out") }
                        IconButton(onClick = { zoom = (zoom + 0.5f).coerceAtMost(4f) }, enabled = zoom < 4f) { Icon(Icons.Rounded.Add, "Zoom in") }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(focused?.app?.ifBlank { "Your desktop" } ?: "Your desktop", style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (current && image != null) "Still image" else "Current app", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
            }
            IconButton(onClick = onRefresh, enabled = available && focused != null && !loading) { Icon(Icons.Rounded.Refresh, "Refresh current app preview", Modifier.size(20.dp)) }
            IconButton(onClick = onExpand) { Icon(if (expanded) Icons.Rounded.CloseFullscreen else Icons.Rounded.OpenInFull, if (expanded) "Collapse preview" else "Expand preview", Modifier.size(20.dp)) }
        }
    }
}
