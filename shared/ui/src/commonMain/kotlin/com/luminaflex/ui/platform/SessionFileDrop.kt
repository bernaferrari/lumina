package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Drag-and-drop file upload onto the session canvas.
 * Desktop uses [SessionWindowHost.setFileDropHandler]; mobile uses this modifier.
 */
@Composable
expect fun rememberSessionFileDropModifier(
    enabled: Boolean,
    onFilesDropped: (List<String>) -> Unit,
): Modifier