package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** iOS drag-and-drop into remote sessions is not yet wired; use Send file from the toolbar. */
@Composable
actual fun rememberSessionFileDropModifier(
    enabled: Boolean,
    onFilesDropped: (List<String>) -> Unit,
): Modifier = Modifier