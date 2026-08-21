package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.luminaflex.ui.viewmodel.SessionViewModel

/** Desktop physical keyboard / wheel; no-op on touch platforms. */
@Composable
expect fun Modifier.sessionHardwareInput(
    enabled: Boolean,
    reverseScroll: Boolean,
    viewModel: SessionViewModel,
): Modifier
