package com.luminaflex.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.WifiOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.luminaflex.domain.model.ConnectionStatus
import com.luminaflex.ui.res.*
import com.luminaflex.ui.theme.LuminaExpressiveMotion
import org.jetbrains.compose.resources.stringResource

/** Semantic tone for transient feedback surfaces. */
enum class LuminaFeedbackTone {
    Neutral,
    Success,
    Warning,
    Error,
    Connecting,
}

/**
 * Toast surface: enters from below at scale 0.96 (never 0), exits faster,
 * announces via live region for screen readers.
 */
@Composable
fun LuminaToast(message: String, visible: Boolean, tone: LuminaFeedbackTone = LuminaFeedbackTone.Neutral, modifier: Modifier = Modifier) {
    val effectsSpec = LuminaExpressiveMotion.fastEffectsSpec<Float>()
    val spatialSpec = LuminaExpressiveMotion.fastSpatialSpec<Float>()

    AnimatedVisibility(
        visible = visible && message.isNotBlank(),
        enter =
        fadeIn(effectsSpec) +
            scaleIn(initialScale = 0.96f, animationSpec = spatialSpec) +
            slideInVertically(initialOffsetY = { it / 4 }),
        exit =
        fadeOut(effectsSpec) +
            scaleOut(targetScale = 0.98f, animationSpec = spatialSpec) +
            slideOutVertically(targetOffsetY = { it / 6 }),
        modifier = modifier,
    ) {
        val (container, onContainer, icon) = feedbackColors(tone)
        Surface(
            shape = MaterialTheme.shapes.large,
            color = container,
            tonalElevation = 4.dp,
            shadowElevation = 8.dp,
            modifier =
            Modifier
                .fillMaxWidth()
                .semantics {
                    contentDescription = message
                    liveRegion = LiveRegionMode.Polite
                },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = onContainer,
                    modifier = Modifier.size(22.dp),
                )
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = onContainer,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** Live connection status pill with a status dot when active/connecting. */
@Composable
fun LuminaConnectionStatusPill(status: ConnectionStatus, modifier: Modifier = Modifier, detail: String? = null) {
    val tone =
        when (status) {
            ConnectionStatus.CONNECTED -> LuminaFeedbackTone.Success
            ConnectionStatus.CONNECTING, ConnectionStatus.NEGOTIATING -> LuminaFeedbackTone.Connecting
            ConnectionStatus.RECONNECTING -> LuminaFeedbackTone.Warning
            ConnectionStatus.ERROR -> LuminaFeedbackTone.Error
            ConnectionStatus.DISCONNECTED -> LuminaFeedbackTone.Neutral
        }
    val label = detail ?: sessionStatusCopy(status)
    val (container, onContainer, _) = feedbackColors(tone)
    val pulse =
        status == ConnectionStatus.CONNECTING ||
            status == ConnectionStatus.NEGOTIATING ||
            status == ConnectionStatus.RECONNECTING ||
            status == ConnectionStatus.CONNECTED

    Surface(
        modifier =
        modifier.semantics {
            contentDescription = "Connection: $label"
            liveRegion = LiveRegionMode.Polite
        },
        shape = MaterialTheme.shapes.large,
        color = container.copy(alpha = 0.92f),
        tonalElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LuminaStatusDot(active = pulse)
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                color = onContainer,
            )
        }
    }
}

/** Friendly session status line for headers and overlays. */
@Composable
fun sessionStatusCopy(status: ConnectionStatus): String = when (status) {
    ConnectionStatus.CONNECTED -> stringResource(Res.string.status_connected)
    ConnectionStatus.CONNECTING, ConnectionStatus.NEGOTIATING -> stringResource(Res.string.status_connecting)
    ConnectionStatus.RECONNECTING -> stringResource(Res.string.status_reconnecting)
    ConnectionStatus.ERROR -> stringResource(Res.string.status_error)
    ConnectionStatus.DISCONNECTED -> stringResource(Res.string.status_not_connected)
}

/** Secondary hint under the status line — actionable, not technical. */
fun sessionStatusHint(status: ConnectionStatus, hotCornersEnabled: Boolean = false): String = when (status) {
    ConnectionStatus.CONNECTED ->
        if (hotCornersEnabled) {
            "Tap ≡ for controls · corners for quick actions"
        } else {
            "Tap ≡ for controls, files, and display options"
        }
    ConnectionStatus.CONNECTING, ConnectionStatus.NEGOTIATING -> "Setting up a secure connection…"
    ConnectionStatus.RECONNECTING -> "Hang tight — restoring your session"
    ConnectionStatus.ERROR -> "Check the host is awake and reachable"
    ConnectionStatus.DISCONNECTED -> "Ready when you are"
}

@Composable
private fun feedbackColors(tone: LuminaFeedbackTone): Triple<Color, Color, ImageVector> {
    val scheme = MaterialTheme.colorScheme
    return when (tone) {
        LuminaFeedbackTone.Success ->
            Triple(
                scheme.tertiaryContainer,
                scheme.onTertiaryContainer,
                Icons.Rounded.CheckCircle,
            )
        LuminaFeedbackTone.Warning ->
            Triple(
                scheme.secondaryContainer,
                scheme.onSecondaryContainer,
                Icons.Rounded.WifiOff,
            )
        LuminaFeedbackTone.Error ->
            Triple(
                scheme.errorContainer,
                scheme.onErrorContainer,
                Icons.Rounded.ErrorOutline,
            )
        LuminaFeedbackTone.Connecting ->
            Triple(
                scheme.primaryContainer,
                scheme.onPrimaryContainer,
                Icons.Rounded.Info,
            )
        LuminaFeedbackTone.Neutral ->
            Triple(
                scheme.inverseSurface,
                scheme.inverseOnSurface,
                Icons.Rounded.Info,
            )
    }
}
