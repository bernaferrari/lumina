package com.luminaflex.ui.screens

import androidx.compose.ui.geometry.Size
import com.luminaflex.domain.model.ConnectionStatus

internal fun sessionStatusLabel(status: ConnectionStatus): String = when (status) {
    ConnectionStatus.CONNECTED -> "Connected"
    ConnectionStatus.CONNECTING, ConnectionStatus.NEGOTIATING -> "Connecting…"
    ConnectionStatus.RECONNECTING -> "Reconnecting…"
    ConnectionStatus.ERROR -> "Couldn't connect"
    ConnectionStatus.DISCONNECTED -> "Not connected"
}

internal fun connectingMessage(status: ConnectionStatus, decoding: Boolean): String = when {
    decoding -> "Almost there — loading the screen…"
    status == ConnectionStatus.RECONNECTING -> "Connection dropped — trying again…"
    status == ConnectionStatus.ERROR -> "Check that the other device is awake and on the same network."
    else -> "Setting up a secure connection…"
}

/** Map canvas tap coordinates into normalized frame space (letterboxed content). */
internal fun mapToFrame(
    x: Float,
    y: Float,
    canvasSize: Size,
    frameWidth: Int,
    frameHeight: Int,
): Pair<Float, Float> {
    val scale = minOf(canvasSize.width / frameWidth, canvasSize.height / frameHeight)
    val drawWidth = frameWidth * scale
    val drawHeight = frameHeight * scale
    val offsetX = (canvasSize.width - drawWidth) / 2f
    val offsetY = (canvasSize.height - drawHeight) / 2f
    val normalizedX = ((x - offsetX) / drawWidth).coerceIn(0f, 1f)
    val normalizedY = ((y - offsetY) / drawHeight).coerceIn(0f, 1f)
    return normalizedX to normalizedY
}
