package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.luminaflex.ui.viewmodel.SessionViewModel

@Suppress("UNUSED_PARAMETER")
@Composable
actual fun Modifier.sessionHardwareInput(
    enabled: Boolean,
    reverseScroll: Boolean,
    viewModel: SessionViewModel,
): Modifier = this
