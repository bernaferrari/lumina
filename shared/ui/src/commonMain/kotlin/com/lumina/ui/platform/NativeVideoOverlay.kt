package com.lumina.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment

/** Keeps session controls above platform video surfaces without changing their content. */
@Composable
expect fun NativeVideoOverlay(alignment: Alignment, focusable: Boolean = false, content: @Composable () -> Unit)
