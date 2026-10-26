package com.lumina.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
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
import com.lumina.domain.model.ConnectionStatus
import com.lumina.ui.res.*
import com.lumina.ui.theme.LuminaExpressiveMotion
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
    val statusDescription = stringResource(Res.string.connection_status_description, label)
    val (container, onContainer, _) = feedbackColors(tone)
    val pulse =
        status == ConnectionStatus.CONNECTING ||
            status == ConnectionStatus.NEGOTIATING ||
            status == ConnectionStatus.RECONNECTING ||
            status == ConnectionStatus.CONNECTED

    Surface(
        modifier =
        modifier.semantics {
            contentDescription = statusDescription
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
@Composable
fun sessionStatusHint(status: ConnectionStatus, hotCornersEnabled: Boolean = false): String = stringResource(
    when (status) {
        ConnectionStatus.CONNECTED ->
            if (hotCornersEnabled) {
                Res.string.aui_status_hint_connected_hot_corners
            } else {
                Res.string.aui_status_hint_connected
            }
        ConnectionStatus.CONNECTING, ConnectionStatus.NEGOTIATING -> Res.string.aui_status_hint_connecting
        ConnectionStatus.RECONNECTING -> Res.string.aui_status_hint_reconnecting
        ConnectionStatus.ERROR -> Res.string.aui_status_hint_error
        ConnectionStatus.DISCONNECTED -> Res.string.aui_status_hint_disconnected
    },
)

@Composable
private fun feedbackColors(tone: LuminaFeedbackTone): Triple<Color, Color, ImageVector> {
    val scheme = MaterialTheme.colorScheme
    return when (tone) {
        LuminaFeedbackTone.Success ->
            Triple(
                scheme.tertiaryContainer,
                scheme.onTertiaryContainer,
                com.lumina.ui.components.home.OmarchyHomeIcons.Check,
            )
        LuminaFeedbackTone.Warning ->
            Triple(
                scheme.secondaryContainer,
                scheme.onSecondaryContainer,
                com.lumina.ui.components.home.OmarchyHomeIcons.WifiOff,
            )
        LuminaFeedbackTone.Error ->
            Triple(
                scheme.errorContainer,
                scheme.onErrorContainer,
                com.lumina.ui.components.home.OmarchyHomeIcons.Warning,
            )
        LuminaFeedbackTone.Connecting ->
            Triple(
                scheme.primaryContainer,
                scheme.onPrimaryContainer,
                com.lumina.ui.components.home.OmarchyHomeIcons.Info,
            )
        LuminaFeedbackTone.Neutral ->
            Triple(
                scheme.inverseSurface,
                scheme.inverseOnSurface,
                com.lumina.ui.components.home.OmarchyHomeIcons.Info,
            )
    }
}

/**
 * The app's one snackbar: inset from the safe area (home indicator, navigation bar, keyboard)
 * instead of sitting on it, the same 4dp corners as every card, and no wider than a phone so
 * it reads as a message on a desktop window too.
 */
@Composable
fun LuminaSnackbarHost(
    hostState: androidx.compose.material3.SnackbarHostState,
    modifier: Modifier = Modifier,
    insetSafeArea: Boolean = true,
    /** Extra room at the bottom, so a snackbar rises above a floating button instead of covering it. */
    clearance: androidx.compose.ui.unit.Dp = 0.dp,
) {
    androidx.compose.material3.SnackbarHost(
        hostState = hostState,
        modifier = modifier
            .then(
                if (insetSafeArea) {
                    Modifier.windowInsetsPadding(WindowInsets.safeDrawing)
                } else {
                    Modifier
                },
            )
            .padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 16.dp + clearance)
            .widthIn(max = 560.dp),
    ) { data ->
        val dismissible = androidx.compose.runtime.remember(data) { data.withDismissControl() }
        androidx.compose.material3.Snackbar(dismissible, shape = RoundedCornerShape(4.dp))
    }
}

/**
 * How far the app-wide snackbar must stay above the bottom edge: a page with a floating
 * action button sets it while the button shows (Material puts snackbars above the FAB).
 */
val LocalSnackbarClearance =
    androidx.compose.runtime.staticCompositionLocalOf<androidx.compose.runtime.MutableState<androidx.compose.ui.unit.Dp>?> { null }

/** Show a close control while preserving the host's duration, action and dismissal lifecycle. */
internal fun androidx.compose.material3.SnackbarData.withDismissControl(): androidx.compose.material3.SnackbarData {
    val original = this
    return object : androidx.compose.material3.SnackbarData by original {
        override val visuals = object : androidx.compose.material3.SnackbarVisuals by original.visuals {
            override val withDismissAction = true
        }
    }
}
