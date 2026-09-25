package com.lumina.connectivity.relay

import com.lumina.domain.connectivity.applyTo
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.repository.ConfigRepository

/**
 * Pulls STUN/TURN and canonical relay URL from `GET /v1/bootstrap` into local config.
 */
suspend fun syncRelayBootstrap(relayUrl: String, bootstrapClient: RelayBootstrapClient, configRepository: ConfigRepository): LuminaConfig {
    val bootstrap = bootstrapClient.fetch(relayUrl)
    configRepository.updateConfig { current ->
        current.copy(connectivity = bootstrap.applyTo(current.connectivity))
    }
    return configRepository.getConfig()
}
