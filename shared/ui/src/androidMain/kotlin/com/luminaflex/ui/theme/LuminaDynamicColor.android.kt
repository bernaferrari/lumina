package com.luminaflex.ui.theme

import android.os.Build
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

internal actual fun supportsDynamicAccent(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

@Composable
actual fun rememberLuminaDynamicColorScheme(darkTheme: Boolean, accent: String): ColorScheme {
    // Android 12+: derive from the real system wallpaper colors.
    if (accent == "dynamic" && supportsDynamicAccent()) {
        val context = LocalContext.current
        return if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    }
    // Below 12: fall back to the brand-seed-derived scheme (material-kolor).
    return luminaSeedColorScheme(darkTheme, accent)
}
