package com.luminaflex.ui.screens

import androidx.compose.runtime.Composable
import com.luminaflex.domain.model.ConnectionStatus
import com.luminaflex.ui.components.sessionStatusCopy
import com.luminaflex.ui.res.*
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
