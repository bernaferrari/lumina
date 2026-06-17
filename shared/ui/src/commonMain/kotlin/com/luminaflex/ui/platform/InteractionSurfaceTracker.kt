package com.luminaflex.ui.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import com.luminaflex.eventlog.InteractionLogger
import org.koin.compose.koinInject

/**
 * Records [InteractionKind.ENTER] when composed and [InteractionKind.EXIT] on dispose.
 * Use for screens, sheets, and overlays.
 */
@Composable
fun TrackInteractionSurface(
    surface: String,
    attrs: Map<String, String> = emptyMap(),
    logger: InteractionLogger = koinInject(),
) {
    DisposableEffect(surface, attrs) {
        logger.enter(surface, attrs)
        onDispose { logger.exit(surface, attrs) }
    }
}