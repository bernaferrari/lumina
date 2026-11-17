package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * UIKit drop interaction does not currently expose a stable Compose Multiplatform
 * interop surface. iOS uploads remain available through the file picker.
 */
@Composable
actual fun <T : Any> rememberSessionFileDropModifier(
    enabled: Boolean,
    selectOwner: () -> T?,
    onFilesDropped: (T, List<String>) -> Unit,
): Modifier = Modifier
