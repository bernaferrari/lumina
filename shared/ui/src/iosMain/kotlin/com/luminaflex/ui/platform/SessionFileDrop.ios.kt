package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * UIKit drop interaction does not currently expose a stable Compose Multiplatform
 * interop surface. iOS uploads remain available through the file picker.
 */
@Composable
actual fun rememberSessionFileDropModifier(enabled: Boolean, onFilesDropped: (List<String>) -> Unit): Modifier = Modifier
