package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
actual fun rememberSessionFileDropModifier(
    enabled: Boolean,
    onFilesDropped: (List<String>) -> Unit,
): Modifier = Modifier.onFileDrop(enabled, onFilesDropped)