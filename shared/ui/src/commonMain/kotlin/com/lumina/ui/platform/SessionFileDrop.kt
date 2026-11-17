package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Drag-and-drop file upload onto the session canvas.
 * Desktop uses [SessionWindowHost.setFileDropHandler]; mobile uses this modifier.
 */
@Composable
expect fun <T : Any> rememberSessionFileDropModifier(
    enabled: Boolean,
    selectOwner: () -> T?,
    onFilesDropped: (T, List<String>) -> Unit,
): Modifier
