package com.lumina.ui.platform

import android.app.Activity
import android.content.res.Configuration
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

// Window bar colors are deprecated because Android 15 always draws edge to edge, where
// they no longer apply; on older releases they are still what tints the bars.
@Suppress("DEPRECATION")
@Composable
actual fun CompanionSystemBars(background: Color, darkIcons: Boolean) {
    val configuration = LocalConfiguration.current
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

    DisposableEffect(window, view, background, darkIcons, configuration.orientation, configuration.uiMode) {
        val previousStatus = window.statusBarColor
        val previousNavigation = window.navigationBarColor
        val controller = WindowCompat.getInsetsController(window, view)
        val previousLightStatus = controller.isAppearanceLightStatusBars
        val previousLightNavigation = controller.isAppearanceLightNavigationBars

        window.statusBarColor = background.toArgb()
        window.navigationBarColor = background.toArgb()
        controller.isAppearanceLightStatusBars = darkIcons
        controller.isAppearanceLightNavigationBars = darkIcons
        // On its side a phone has little height to spare: the remote takes the whole screen,
        // and a swipe from an edge brings the bars back for a moment. Upright, the clock and
        // battery stay, as people expect from their phone.
        val previousBehavior = controller.systemBarsBehavior
        val landscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (landscape) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        }

        onDispose {
            if (landscape) {
                controller.show(WindowInsetsCompat.Type.systemBars())
                controller.systemBarsBehavior = previousBehavior
            }
            window.statusBarColor = previousStatus
            window.navigationBarColor = previousNavigation
            controller.isAppearanceLightStatusBars = previousLightStatus
            controller.isAppearanceLightNavigationBars = previousLightNavigation
        }
    }
}
