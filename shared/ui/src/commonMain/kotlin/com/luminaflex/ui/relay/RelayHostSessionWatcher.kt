package com.luminaflex.ui.relay

import com.luminaflex.connectivity.relay.RelayDeviceRegistry
import com.luminaflex.domain.model.iceServersFromConfig
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.engine.rust.RustEngineBridge
import com.luminaflex.ui.platform.isLocalHostRunning
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.koin.core.annotation.Singleton

/** Accepts inbound relay viewer sessions over WebRTC while this device is sharing. */
@Singleton
class RelayHostSessionWatcher(
    private val relayDeviceRegistry: RelayDeviceRegistry,
    private val configRepository: ConfigRepository,
    private val rustBridge: RustEngineBridge,
) {
    private var job: Job? = null
    private var activeSessionId: String? = null

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job =
            scope.launch {
                while (isActive) {
                    pollPendingSession()
                    delay(2_000)
                }
            }
    }

    fun stop() {
        job?.cancel()
        job = null
        activeSessionId = null
    }

    private suspend fun pollPendingSession() {
        if (!isLocalHostRunning()) return

        val config = configRepository.getConfig()
        val relayUrl =
            config.connectivity.relayUrl
                ?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return
        val deviceId =
            config.connectivity.relayDeviceId
                ?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return
        val token =
            config.connectivity.relayDeviceToken
                ?.trim()
                ?.takeIf { it.isNotEmpty() } ?: return

        val pending = relayDeviceRegistry.fetchPendingSession(relayUrl, deviceId, token) ?: return
        if (pending.sessionId == activeSessionId) return
        if (pending.agreedTransport != null && !pending.agreedTransport.equals("WEBRTC", ignoreCase = true)) return

        val iceServers = pending.iceServers.ifEmpty { config.connectivity.iceServersFromConfig() }
        val stunUrl = iceServers.takeIf { it.isNotEmpty() }?.let { Json.encodeToString(it) }

        runCatching {
            rustBridge.webrtcConnectHost(
                signalingUrl = pending.relayEndpoint,
                sessionId = pending.sessionId,
                sessionToken = encodeRelayHostAuthorization(
                    pending.sessionToken,
                    pending.e2eeSecret ?: config.connectivity.relayDevicePassword,
                ),
                stunUrl = stunUrl,
            )
            activeSessionId = pending.sessionId
        }
    }
}

/** Pass credentials with this connection, never through shared viewer/LAN host state. */
internal fun encodeRelayHostAuthorization(token: String, credential: String?): String =
    credential?.let { Json.encodeToString(RelayHostAuthorization(luminaHostAuth = 1, sessionToken = token, credential = it)) } ?: token

@Serializable
private data class RelayHostAuthorization(val luminaHostAuth: Int, val sessionToken: String, val credential: String)
