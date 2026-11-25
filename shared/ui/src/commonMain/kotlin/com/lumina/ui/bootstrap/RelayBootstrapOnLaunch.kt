package com.lumina.ui.bootstrap

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.lumina.connectivity.relay.RelayBootstrapClient
import com.lumina.connectivity.relay.syncRelayBootstrap
import com.lumina.domain.coroutines.suspendRunCatching
import com.lumina.domain.repository.ConfigRepository
import org.koin.compose.koinInject

/** Pull STUN/TURN from relay when `connectivity.relayUrl` is set (once per app launch). */
@Composable
fun RelayBootstrapOnLaunch() {
    val configRepository: ConfigRepository = koinInject()
    val bootstrapClient: RelayBootstrapClient = koinInject()
    LaunchedEffect(Unit) {
        val config = configRepository.getConfig()
        val url =
            config.connectivity.relayUrl
                ?.trim()
                ?.trimEnd('/')
                ?.takeIf { it.isNotEmpty() }
                ?: return@LaunchedEffect
        suspendRunCatching { syncRelayBootstrap(url, bootstrapClient, configRepository) }
    }
}
