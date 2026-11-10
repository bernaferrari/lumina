package com.lumina.ui.platform

import androidx.compose.runtime.Composable

/** Keep the display on while the viewer is showing an active remote session. */
@Composable
internal expect fun KeepSessionScreenAwake(active: Boolean)
