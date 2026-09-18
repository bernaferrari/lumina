package com.luminaflex.ui.components.session

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.luminaflex.engine.protocol.*
import com.luminaflex.engine.sunshine.*
import com.luminaflex.ui.render.SunshineVideoSurface

/** One persistent video surface. Tools open above it without detaching the decoder. */
@Composable
internal fun CompanionLiveRemote(
    snapshot: DesktopCompanionSnapshot,
    enabled: Boolean,
    invoke: (DesktopCompanionAction) -> Unit,
    controller: SunshineStreamController?,
    stream: SunshineStreamState,
    videoWanted: Boolean,
    paired: Boolean,
    pairing: Boolean,
    pairingPin: String?,
    host: String?,
    error: String?,
    onRetry: () -> Unit,
    onPair: () -> Unit,
    onCancelPair: () -> Unit,
    onDeck: () -> Unit,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var mode by rememberSaveable { mutableStateOf(SunshinePointerMode.Trackpad) }
    var transform by remember(controller) { mutableStateOf(SunshineViewportTransform()) }
    var viewport by remember { mutableStateOf(Size.Zero) }
    var keyboard by remember { mutableStateOf(false) }
    var modeMenu by remember { mutableStateOf(false) }
    var workspaceMenu by remember { mutableStateOf(false) }
    var pairingDialog by remember { mutableStateOf(false) }
    var windowMenu by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val live = stream.phase == SunshineStreamPhase.STREAMING
    val inputEnabled = enabled && live && videoWanted
    val videoSize = Size(stream.width.takeIf { it > 0 }?.toFloat() ?: 1280f, stream.height.takeIf { it > 0 }?.toFloat() ?: 720f)
    val focused = snapshot.windows.firstOrNull { it.focused }
    val workspace = snapshot.workspaces.firstOrNull { it.active }
    LaunchedEffect(viewport, videoSize) { transform = transform.copy(pan = SunshineViewportMath.clampPan(viewport, videoSize, transform.zoom, transform.pan)) }
    LaunchedEffect(paired) { if (paired) pairingDialog = false }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val landscape = maxWidth > maxHeight
        val video: @Composable (Modifier) -> Unit = { videoModifier ->
            Box(videoModifier.clip(RoundedCornerShape(12.dp)).background(Color.Black)
                .onSizeChanged { viewport = Size(it.width.toFloat(), it.height.toFloat()) }
                .then(if (inputEnabled) Modifier.sunshineGestures(mode, viewport, videoSize, transform, { transform = it }, { controller?.sendInput(it.toSunshineInput()) }) else Modifier),
                contentAlignment = Alignment.Center) {
                // Keep the native view attached through connecting/failure; no still-image fallback.
                if (controller != null) BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    val ratio = videoSize.width / videoSize.height
                    val width = minOf(maxWidth, maxHeight * ratio)
                    SunshineVideoSurface(controller, Modifier.size(width, width / ratio), transform.zoom, transform.pan.x, transform.pan.y, videoSize.width.toInt(), videoSize.height.toInt())
                }
                if (!live) Surface(color = colors.background.copy(alpha = .94f), modifier = Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
                        val failure = error ?: stream.error
                        when {
                            pairing -> { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp); Text("Waiting for pairing…") }
                            failure != null || stream.phase == SunshineStreamPhase.FAILED -> {
                                Icon(Icons.Rounded.WifiOff, null, Modifier.size(28.dp))
                                Text("Video interrupted", style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
                                Text(failure ?: "The stream stopped.", modifier = Modifier.widthIn(max = 300.dp), style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center, color = colors.onSurfaceVariant)
                                if (paired) TextButton(onClick = onRetry) { Text("Retry") }
                                else Button(onClick = { pairingDialog = true }) { Text("Pair Sunshine") }
                            }
                            !paired -> {
                                Icon(Icons.Rounded.ScreenShare, null, Modifier.size(28.dp))
                                Text("Connect live video", style = MaterialTheme.typography.titleMedium)
                                Text("Pair with Sunshine once on this computer.", style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                                Button(onClick = { pairingDialog = true }) { Text("Pair Sunshine") }
                            }
                            else -> { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp); Text("Connecting video…", style = MaterialTheme.typography.bodyMedium) }
                        }
                    }
                }
            }
        }
        val dock: @Composable (Modifier) -> Unit = { dockModifier ->
            Column(dockModifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(start = 8.dp)) {
                        Text(focused?.let(::companionWindowLabel) ?: "Windows", style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (!videoWanted) Text("Video off", style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    }
                    Box {
                        TextButton(onClick = { workspaceMenu = true }) {
                            Text(workspace?.let { "Workspace ${it.id}" } ?: "Workspaces", style = MaterialTheme.typography.labelSmall)
                            Icon(Icons.Rounded.ExpandMore, null, Modifier.size(16.dp))
                        }
                        DropdownMenu(workspaceMenu, { workspaceMenu = false }) {
                            snapshot.workspaces.distinctBy { it.id }.forEach { destination ->
                                DropdownMenuItem(text = { Text(if (destination.name == destination.id.toString()) "Workspace ${destination.id}" else "${destination.id} · ${destination.name}") }, enabled = enabled,
                                    onClick = { workspaceMenu = false; invoke(DesktopCompanionAction("workspace", destination.id.toString())) })
                            }
                        }
                    }
                    Box {
                        IconButton(onClick = { windowMenu = true }) { Icon(Icons.Rounded.MoreHoriz, "Window actions") }
                        DropdownMenu(windowMenu, { windowMenu = false }) {
                            listOf("semantic:fullscreen" to "Fullscreen", "semantic:floating" to if (focused?.floating == true) "Tile window" else "Float window").forEach { (id, label) ->
                                DropdownMenuItem(text = { Text(label) }, enabled = companionQuickAction(snapshot, enabled, id) != null,
                                    onClick = { windowMenu = false; companionQuickAction(snapshot, enabled, id)?.let(invoke) })
                            }
                            if (focused != null && "move_window_to_workspace" in snapshot.capabilities) snapshot.workspaces.filter { it.id > 0 && it.id != focused.workspaceId }.forEach { destination ->
                                DropdownMenuItem(text = { Text("Move to workspace ${destination.id}") }, enabled = enabled,
                                    onClick = { windowMenu = false; companionMoveAction(snapshot, enabled, focused.address, destination.id)?.let(invoke) })
                            }
                        }
                    }
                }
                CompanionWindowCarousel(snapshot, enabled, invoke)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                    Box {
                        TextButton(onClick = { modeMenu = true }) { Text(mode.name, style = MaterialTheme.typography.labelMedium); Icon(Icons.Rounded.ExpandMore, null, Modifier.size(16.dp)) }
                        DropdownMenu(modeMenu, { modeMenu = false }) {
                            SunshinePointerMode.entries.forEach { item -> DropdownMenuItem(text = { Text(item.name) }, onClick = { mode = item; modeMenu = false }) }
                            DropdownMenuItem(text = { Text("Fit desktop") }, onClick = { transform = SunshineViewportTransform(); modeMenu = false })
                        }
                    }
                    IconButton(onClick = { keyboard = true }, enabled = inputEnabled) { Icon(Icons.Rounded.Keyboard, "Keyboard") }
                    TextButton(onClick = onDeck) { Icon(Icons.Rounded.GridView, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Deck") }
                    TextButton(onClick = onMenu) { Icon(Icons.Rounded.Apps, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Menu") }
                }
            }
        }
        if (landscape && videoWanted) Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            video(Modifier.weight(1f).fillMaxHeight()); dock(Modifier.width(300.dp))
        } else Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (videoWanted) video(Modifier.weight(1f).fillMaxWidth()) else Spacer(Modifier.weight(1f))
            dock(Modifier.fillMaxWidth())
        }
    }
    CompanionStreamKeyboard(visible = keyboard && inputEnabled, onDismiss = { keyboard = false }, onInput = { controller?.sendInput(it) })
    if (pairingDialog) AlertDialog(
        onDismissRequest = { if (!pairing) pairingDialog = false }, title = { Text("Pair Sunshine") },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Enter Lumina’s PIN in Sunshine on ${host ?: "your computer"}.")
            pairingPin?.let { Text(it, style = MaterialTheme.typography.displaySmall) }
            error?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        } },
        confirmButton = { TextButton(onClick = onPair, enabled = !pairing && pairingPin == null) { Text(if (pairing) "Pairing…" else "Begin pairing") } },
        dismissButton = { TextButton(onClick = { onCancelPair(); pairingDialog = false }) { Text("Cancel") } },
    )
}
