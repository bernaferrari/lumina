package com.lumina.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toArgb
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.repository.ConfigRepository
import com.lumina.eventlog.InteractionLogger
import com.lumina.eventlog.RuntimeHealthRecorder
import com.lumina.ui.bootstrap.RelayBootstrapOnLaunch
import com.lumina.ui.navigation.LuminaNavHost
import com.lumina.ui.platform.LocalSessionWindowHost
import com.lumina.ui.platform.NoOpSessionWindowHost
import com.lumina.ui.platform.PlatformChrome
import com.lumina.ui.platform.SessionWindowHost
import com.lumina.ui.platform.interactionLogPlatformId
import com.lumina.ui.security.AppLockGate
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.theme.isAutomaticAppearance
import com.lumina.ui.theme.omarchyWebsiteTheme
import com.lumina.ui.theme.rememberLocalOmarchyTheme
import com.lumina.ui.theme.rememberLuminaDynamicColorScheme
import org.koin.compose.koinInject

@Composable
fun LuminaApp(
    sessionWindowHost: SessionWindowHost = NoOpSessionWindowHost,
    logAppClose: Boolean = false,
    initialDeepLink: String? = null,
    deepLinkRevision: Int = 0,
    /** iOS 26: the system's navigation stack hosts the pages (see [NativeNavigation]). */
    nativeNavigation: com.lumina.ui.navigation.NativeNavigation? = null,
    /** Set to render one page of that stack instead of the whole app. */
    page: Any? = null,
    /** The theme's accent and darkness, so native bars can match it. */
    onAppearance: ((accentArgb: Long, dark: Boolean) -> Unit)? = null,
) {
    val configRepository: ConfigRepository = koinInject()
    val interactionLogger: InteractionLogger = koinInject()
    val runtimeHealthRecorder: RuntimeHealthRecorder = koinInject()
    val config by configRepository.observeConfig().collectAsState(initial = LuminaConfig())

    DisposableEffect(runtimeHealthRecorder) {
        runtimeHealthRecorder.install(interactionLogPlatformId)
        onDispose(runtimeHealthRecorder::recordCleanShutdown)
    }

    LaunchedEffect(config.features.developerMode) {
        if (config.features.developerMode) {
            interactionLogger.lifecycle(
                "app_launch",
                mapOf("platform" to interactionLogPlatformId),
            )
        }
    }

    if (logAppClose && config.features.developerMode) {
        DisposableEffect(Unit) {
            onDispose {
                interactionLogger.lifecycle(
                    "app_close",
                    mapOf("platform" to interactionLogPlatformId),
                )
            }
        }
    }
    // Automatic appearance wears this computer's own Omarchy theme when it has one.
    val localTheme = if (isAutomaticAppearance(config.app.accent, config.app.theme)) rememberLocalOmarchyTheme() else null
    val darkTheme =
        localTheme?.dark ?: omarchyWebsiteTheme(config.app.accent)?.dark ?: when (config.app.theme) {
            "dark" -> true
            "light" -> false
            else -> isSystemInDarkTheme()
        }
    val seededScheme = rememberLuminaDynamicColorScheme(darkTheme, config.app.accent)
    val dynamicScheme = remember(localTheme, seededScheme) { localTheme?.colorScheme() ?: seededScheme }

    if (onAppearance != null) {
        val accent = dynamicScheme.primary.toArgb().toLong() and 0xFFFFFFFFL
        LaunchedEffect(accent, darkTheme) { onAppearance(accent, darkTheme) }
    }

    CompositionLocalProvider(
        LocalSessionWindowHost provides sessionWindowHost,
        com.lumina.ui.navigation.LocalNativeNavigation provides nativeNavigation,
    ) {
        LuminaTheme(darkTheme = darkTheme, colorSchemeOverride = dynamicScheme) {
            val pageRoute = page as? androidx.navigation3.runtime.NavKey
            if (pageRoute != null && nativeNavigation != null) {
                // A page pushed by the system stack: the root already unlocked and bootstrapped.
                PlatformChrome()
                com.lumina.ui.navigation.LuminaNativePage(pageRoute, nativeNavigation)
            } else {
                RelayBootstrapOnLaunch()
                AppLockGate(config = config) {
                    PlatformChrome()
                    LuminaNavHost(initialDeepLink = initialDeepLink, deepLinkRevision = deepLinkRevision)
                }
            }
        }
    }
}
