package com.lumina.ui.platform

import androidx.compose.runtime.Composable

@Composable
internal actual fun rememberCodeScanner(onScanned: (String) -> Unit): (() -> Unit)? = null
