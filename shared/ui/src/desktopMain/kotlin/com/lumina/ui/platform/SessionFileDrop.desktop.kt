package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

@Composable
actual fun <T : Any> rememberSessionFileDropModifier(
    enabled: Boolean,
    selectOwner: () -> T?,
    onFilesDropped: (T, List<String>) -> Unit,
): Modifier =
    Modifier.onFileDrop(enabled) { paths -> selectOwner()?.let { owner -> onFilesDropped(owner, paths) } }
