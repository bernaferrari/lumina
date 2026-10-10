package com.lumina.ui.platform

import androidx.compose.runtime.Composable

/**
 * Opens the system's code scanner and hands back what it read, or null where this
 * device has no camera scanner (desktops). The caller decides what the text means.
 */
@Composable
internal expect fun rememberCodeScanner(onScanned: (String) -> Unit): (() -> Unit)?
