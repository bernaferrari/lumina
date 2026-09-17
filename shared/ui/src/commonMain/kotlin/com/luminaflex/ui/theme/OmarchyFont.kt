package com.luminaflex.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.luminaflex.ui.res.Res
import com.luminaflex.ui.res.jetbrains_mono_bold
import com.luminaflex.ui.res.jetbrains_mono_regular
import org.jetbrains.compose.resources.Font

/**
 * The upstream JetBrains Mono family used by Omarchy's developer-facing surfaces.
 *
 * Keep this as a composable resource lookup so every supported Compose target loads
 * the same bundled files without relying on a host-installed font.
 */
@Composable
fun omarchyFontFamily(): FontFamily = FontFamily(
    Font(Res.font.jetbrains_mono_regular, FontWeight.Normal),
    Font(Res.font.jetbrains_mono_bold, FontWeight.Bold),
)
