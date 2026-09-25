package com.lumina.ui.screens

import androidx.compose.runtime.Composable
import com.lumina.domain.model.ConnectionStatus
import com.lumina.ui.components.sessionStatusCopy
import com.lumina.ui.res.*
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun sessionStatusLabel(status: ConnectionStatus): String = sessionStatusCopy(status)

@Composable
internal fun connectingMessage(status: ConnectionStatus, decoding: Boolean): String = when {
    decoding -> stringResource(Res.string.connecting_decoding)
    status == ConnectionStatus.RECONNECTING -> stringResource(Res.string.connecting_reconnecting)
    status == ConnectionStatus.ERROR -> stringResource(Res.string.connecting_error)
    else -> stringResource(Res.string.connecting_setup)
}
