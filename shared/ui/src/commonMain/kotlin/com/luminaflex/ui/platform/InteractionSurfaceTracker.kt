package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.eventlog.InteractionLogger
import org.koin.compose.koinInject

/**
 * Records [InteractionKind.ENTER] when composed and [InteractionKind.EXIT] on dispose.
 * Use for screens, sheets, and overlays. No-op unless developer mode is enabled.
 */
@Composable
fun TrackInteractionSurface(
    surface: String,
    attrs: Map<String, String> = emptyMap(),
    logger: InteractionLogger = koinInject(),
    configRepository: ConfigRepository = koinInject(),
) {
    val config by configRepository.observeConfig().collectAsState(initial = LuminaConfig())
    if (!config.features.developerMode) return

    DisposableEffect(surface, attrs) {
        logger.enter(surface, attrs)
        onDispose { logger.exit(surface, attrs) }
    }
}
