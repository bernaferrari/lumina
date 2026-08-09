package com.luminaflex.connectivity.relay

import com.luminaflex.connectivity.RelaySession
import com.luminaflex.connectivity.discovery.currentPlatformName
import com.luminaflex.domain.repository.ConfigRepository
import org.koin.core.annotation.Singleton

interface RelayClient {
    /**
     * Open a viewer session against [hostId] on [relayUrl].
     *
     * Requires a device password from config (`viewer.relayConnectPassword` or,
     * when connecting to this device itself, `connectivity.relayDevicePassword`).
     * Uses `POST /v1/devices/connect` — never the legacy unauthenticated
     * `/v1/sessions` mint.
     */
    suspend fun connect(hostId: String, relayUrl: String): RelaySession

    /**
     * Register this host with the relay via `POST /v1/devices/register`.
     * Persists device id / password / token into config. Returns the owner token.
     */
    suspend fun registerHost(hostId: String, relayUrl: String, publicKey: String): String
}

@Singleton(binds = [RelayClient::class])
class KtorRelayClient(private val configRepository: ConfigRepository, private val relayDeviceRegistry: RelayDeviceRegistry) : RelayClient {
    override suspend fun connect(hostId: String, relayUrl: String): RelaySession {
        val config = configRepository.getConfig()
        val password =
            config.viewer.relayConnectPassword?.takeIf { it.isNotBlank() }
                ?: config.connectivity.relayDevicePassword
                    ?.takeIf { it.isNotBlank() && hostId == config.connectivity.relayDeviceId }
                ?: error(
                    "Relay device password required for $hostId. " +
                        "Enter the device password before connecting.",
                )
        val connection =
            relayDeviceRegistry.connectToDevice(
                relayUrl = relayUrl,
                deviceId = hostId,
                password = password,
            )
        return RelaySession(
            sessionId = connection.sessionId,
            relayUrl = relayUrl,
            token = connection.token,
        )
    }

    override suspend fun registerHost(hostId: String, relayUrl: String, publicKey: String): String {
        // publicKey reserved for future hostCert plumbing on devices/register.
        @Suppress("UNUSED_PARAMETER")
        val ignoredPublicKey = publicKey
        val config = configRepository.getConfig()
        val existingId = config.connectivity.relayDeviceId?.takeIf { it.isNotBlank() }
        val name =
            config.connectivity.relayDeviceName?.takeIf { it.isNotBlank() }
                ?: hostId.ifBlank { "Lumina device" }
        val registration =
            relayDeviceRegistry.registerDevice(
                relayUrl = relayUrl,
                name = name,
                platform = currentPlatformName(),
                deviceId = existingId,
                hostCertB64 = null,
            )
        configRepository.updateConfig { current ->
            current.copy(
                connectivity =
                current.connectivity.copy(
                    relayUrl = relayUrl,
                    relayDeviceId = registration.deviceId,
                    relayDevicePassword = registration.password,
                    relayDeviceToken = registration.token,
                    relayDeviceName = registration.name.ifBlank { name },
                ),
            )
        }
        return registration.token
    }
}
