package com.luminaflex.ui.bootstrap

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.luminaflex.connectivity.relay.RelayBootstrapClient
import com.luminaflex.connectivity.relay.syncRelayBootstrap
import com.luminaflex.domain.repository.ConfigRepository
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
        runCatching { syncRelayBootstrap(url, bootstrapClient, configRepository) }
    }
}
