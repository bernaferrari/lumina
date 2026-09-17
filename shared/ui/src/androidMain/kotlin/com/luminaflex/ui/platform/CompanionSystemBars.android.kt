package com.luminaflex.ui.platform

import androidx.compose.material3.ModalBottomSheetProperties
import android.app.Activity
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

@Composable
actual fun CompanionSystemBars(background: Color, darkIcons: Boolean) {
    val context = LocalContext.current
    val view = LocalView.current
    var activityContext = context
    while (activityContext is ContextWrapper && activityContext !is Activity) {
        val base = activityContext.baseContext
        if (base === activityContext) break
        activityContext = base
    }
    val window = (activityContext as? Activity)?.window
    if (window == null) return

    DisposableEffect(window, view, background, darkIcons) {
        val previousStatus = window.statusBarColor
        val previousNavigation = window.navigationBarColor
        val controller = WindowCompat.getInsetsController(window, view)
        val previousLightStatus = controller.isAppearanceLightStatusBars
        val previousLightNavigation = controller.isAppearanceLightNavigationBars

        window.statusBarColor = background.toArgb()
        window.navigationBarColor = background.toArgb()
        controller.isAppearanceLightStatusBars = darkIcons
        controller.isAppearanceLightNavigationBars = darkIcons

        onDispose {
            window.statusBarColor = previousStatus
            window.navigationBarColor = previousNavigation
            controller.isAppearanceLightStatusBars = previousLightStatus
            controller.isAppearanceLightNavigationBars = previousLightNavigation
        }
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
internal actual fun companionSheetProperties(darkIcons: Boolean): ModalBottomSheetProperties =
    ModalBottomSheetProperties(isAppearanceLightStatusBars = darkIcons, isAppearanceLightNavigationBars = darkIcons)
