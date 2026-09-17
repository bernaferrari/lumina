package com.luminaflex.ui.platform

import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

@Composable
actual fun CompanionSystemBars(background: Color, darkIcons: Boolean) = Unit

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
internal actual fun companionSheetProperties(darkIcons: Boolean): ModalBottomSheetProperties = ModalBottomSheetProperties()
