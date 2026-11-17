package com.lumina.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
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
import com.lumina.ui.res.session_try_again
import com.lumina.ui.res.settings_load_failed
import com.lumina.ui.security.AppLockGate
import com.lumina.ui.security.loadedConfiguration
import com.lumina.ui.theme.LuminaTheme
import com.lumina.ui.theme.isAutomaticAppearance
import com.lumina.ui.theme.omarchyWebsiteTheme
import com.lumina.ui.theme.rememberLocalOmarchyTheme
import com.lumina.ui.theme.rememberLuminaDynamicColorScheme
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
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
    // Register the native credential backend before loading persisted secrets.
    koinInject<com.lumina.engine.rust.RustEngineBridge>()
    val configRepository: ConfigRepository = koinInject()
    val interactionLogger: InteractionLogger = koinInject()
    val runtimeHealthRecorder: RuntimeHealthRecorder = koinInject()
    var reload by remember { mutableIntStateOf(0) }
    val configuration = remember(configRepository, reload) {
        configRepository.loadedConfiguration().map { Result.success(it) }.catch { emit(Result.failure(it)) }
    }
    val loadedConfig by configuration.collectAsState(initial = null)
    if (loadedConfig?.isFailure == true) {
        LuminaTheme {
            androidx.compose.foundation.layout.Box(
                androidx.compose.ui.Modifier.fillMaxSize(),
                contentAlignment = androidx.compose.ui.Alignment.Center,
            ) {
                androidx.compose.foundation.layout.Column(
                    horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally,
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(16.dp),
                ) {
                    androidx.compose.material3.Text(
                        org.jetbrains.compose.resources.stringResource(com.lumina.ui.res.Res.string.settings_load_failed),
                    )
                    com.lumina.ui.components.OmarchyButton(onClick = { reload++ }) {
                        androidx.compose.material3.Text(
                            org.jetbrains.compose.resources.stringResource(com.lumina.ui.res.Res.string.session_try_again),
                        )
                    }
                }
            }
        }
        return
    }
    val config = loadedConfig?.getOrNull() ?: return

    if (page == null) {
        val legacyPreviews: com.lumina.ui.preview.HostPreviewStore = koinInject()
        LaunchedEffect(legacyPreviews) { legacyPreviews.removeLegacyPreviews() }
    }

    DisposableEffect(runtimeHealthRecorder) {
        if (page == null) runtimeHealthRecorder.install(interactionLogPlatformId)
        onDispose { if (page == null) runtimeHealthRecorder.recordCleanShutdown() }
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

    val systemReduceMotion = com.lumina.ui.platform.systemReducedMotionRequested()
    CompositionLocalProvider(
        com.lumina.ui.platform.LocalSystemReduceMotion provides systemReduceMotion,
        LocalSessionWindowHost provides sessionWindowHost,
        com.lumina.ui.platform.LocalReduceMotion provides config.app.reduceMotion,
        com.lumina.ui.navigation.LocalNativeNavigation provides nativeNavigation,
    ) {
        LuminaTheme(darkTheme = darkTheme, colorSchemeOverride = dynamicScheme) {
            val pageRoute = page as? androidx.navigation3.runtime.NavKey
            AppLockGate(config = config) {
                if (pageRoute != null && nativeNavigation != null) {
                    // Native pages share the same unlock state and background lock as Home.
                    PlatformChrome()
                    com.lumina.ui.navigation.LuminaNativePage(pageRoute, nativeNavigation)
                } else {
                    RelayBootstrapOnLaunch()
                    PlatformChrome()
                    LuminaNavHost(initialDeepLink = initialDeepLink, deepLinkRevision = deepLinkRevision)
                }
            }
        }
    }
}
