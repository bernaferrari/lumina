package com.luminaflex.ui.platform

import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** Applies the companion surface to system bars where the platform exposes them. */
@Composable
expect fun CompanionSystemBars(background: Color, darkIcons: Boolean)

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
internal expect fun companionSheetProperties(darkIcons: Boolean): ModalBottomSheetProperties
