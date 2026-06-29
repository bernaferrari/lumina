package com.luminaflex.ui.platform

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed

/**
 * Desktop-only Compose modifier that accepts OS file drops onto the session
 * window and forwards the dropped files' absolute paths to [onFilesDropped].
 *
 * Compose Desktop renders into a single heavyweight AWT window, so the drop
 * surface is attached at the window level via [SessionWindowHost.setFileDropHandler],
 * which installs a `java.awt.dnd.DropTarget` (see `DesktopSessionWindowHost`).
 * When [enabled] is `false` the target is cleared so the window stops accepting
 * drops.
 *
 * Mobile platforms have no AWT drag-and-drop surface; this modifier is desktop
 * only (desktopMain) and the host defaults to a no-op elsewhere.
 */
fun Modifier.onFileDrop(
    enabled: Boolean,
    onFilesDropped: (List<String>) -> Unit,
): Modifier = composed {
    val windowHost = LocalSessionWindowHost.current
    // Keep the latest handler without re-running the effect (which would
    // reinstall the DropTarget) on every recomposition.
    val currentHandler by rememberUpdatedState(onFilesDropped)
    DisposableEffect(windowHost, enabled) {
        windowHost.setFileDropHandler(enabled) { paths -> currentHandler(paths) }
        onDispose {
            windowHost.setFileDropHandler(enabled = false, onFilesDropped = null)
        }
    }
    this
}
