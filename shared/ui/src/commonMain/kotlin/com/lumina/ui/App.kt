package com.lumina.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
import com.lumina.ui.theme.LocalOmarchyWallpaper
import com.lumina.ui.theme.omarchyWallpaperForAccent
import com.lumina.ui.theme.omarchyWebsiteTheme
import com.lumina.ui.theme.rememberLuminaDynamicColorScheme
import org.koin.compose.koinInject

@Composable
fun LuminaApp(
    sessionWindowHost: SessionWindowHost = NoOpSessionWindowHost,
    logAppClose: Boolean = false,
    initialDeepLink: String? = null,
    deepLinkRevision: Int = 0,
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
    val darkTheme =
        omarchyWebsiteTheme(config.app.accent)?.dark ?: when (config.app.theme) {
            "dark" -> true
            "light" -> false
            else -> isSystemInDarkTheme()
        }
    val dynamicScheme = rememberLuminaDynamicColorScheme(darkTheme, config.app.accent)

    CompositionLocalProvider(
        LocalSessionWindowHost provides sessionWindowHost,
        LocalOmarchyWallpaper provides omarchyWallpaperForAccent(config.app.accent),
    ) {
        LuminaTheme(darkTheme = darkTheme, colorSchemeOverride = dynamicScheme) {
            RelayBootstrapOnLaunch()
            AppLockGate(config = config) {
                PlatformChrome()
                LuminaNavHost(initialDeepLink = initialDeepLink, deepLinkRevision = deepLinkRevision)
            }
        }
    }
}
