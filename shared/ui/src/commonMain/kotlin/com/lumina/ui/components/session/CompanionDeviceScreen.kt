package com.lumina.ui.components.session

import androidx.compose.runtime.staticCompositionLocalOf
import com.lumina.engine.protocol.DesktopCompanionAction
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import kotlin.math.roundToInt

/**
 * This device's screen as the host should size a matching output: `WIDTHxHEIGHT@SCALE`,
 * in pixels with an even size (encoders need it) and a quarter-step scale Hyprland accepts.
 */
internal fun clientDisplayTarget(widthPx: Int, heightPx: Int, density: Float): String {
    val scale = ((density * 4f).roundToInt() / 4f).coerceIn(1f, 3f)
    fun even(value: Int) = (value.coerceIn(320, 7680) / 2) * 2
    val scaleText = if (scale % 1f == 0f) scale.toInt().toString() else scale.toString()
    return "${even(widthPx)}x${even(heightPx)}@$scaleText"
}

/** The display target for the device the deck is showing on, or null before it's measured. */
internal val LocalClientDisplayTarget = staticCompositionLocalOf<String?> { null }

/**
 * Whether the experimental virtual-output actions are offered. Config-file flag
 * (`features.virtualDisplayLab`), default off: the entry points are hidden while
 * the host-side plumbing stays (RVW-H).
 */
internal val LocalVirtualDisplayLab = staticCompositionLocalOf { false }

internal fun virtualDisplayAction(target: String) = DesktopCompanionAction("virtual_display", target)

internal fun virtualDisplayOffAction() = DesktopCompanionAction("virtual_display_off")

/** Put one window alone on this device's screen, creating that screen when needed. */
internal fun appModeAction(snapshot: DesktopCompanionSnapshot, address: String, target: String?): DesktopCompanionAction =
    DesktopCompanionAction("app_mode", if (snapshot.virtualDisplay == null && target != null) "$address $target" else address)
