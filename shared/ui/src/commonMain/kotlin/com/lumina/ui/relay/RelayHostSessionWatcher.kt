package com.lumina.ui.relay

import com.lumina.connectivity.relay.RelayDeviceRegistry
import com.lumina.domain.model.iceServersFromConfig
import com.lumina.domain.repository.ConfigRepository
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.ui.platform.isLocalHostRunning
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.koin.core.annotation.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Accepts inbound relay viewer sessions over WebRTC while this device is sharing. */
@Singleton
class RelayHostSessionWatcher(
    private val relayDeviceRegistry: RelayDeviceRegistry,
    private val configRepository: ConfigRepository,
    private val rustBridge: RustEngineBridge,
) {
    private var job: Job? = null
    private var activeSessionId: String? = null

    /** Failed accept attempts per pending session id; reset on success. */
    private val sessionAttempts = LinkedHashMap<String, SessionAttempts>()

    private class SessionAttempts {
        var failures = 0
        var retryNotBefore: TimeSource.Monotonic.ValueTimeMark? = null
    }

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
        sessionAttempts.clear()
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

        val attempts = sessionAttempts.getOrPut(pending.sessionId) { SessionAttempts() }
        pruneSessionAttempts()
        // Give up on a session the relay keeps offering but that never accepts,
        // and space retries out instead of hammering the bridge every 2s poll.
        if (attempts.failures >= MAX_SESSION_ATTEMPTS) return
        attempts.retryNotBefore?.let { if (it.hasNotPassedNow()) return }

        val iceServers = pending.iceServers.ifEmpty { config.connectivity.iceServersFromConfig() }
        val stunUrl = iceServers.takeIf { it.isNotEmpty() }?.let { Json.encodeToString(it) }

        try {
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
            sessionAttempts.remove(pending.sessionId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            attempts.failures += 1
            val backoff = backoffFor(attempts.failures)
            attempts.retryNotBefore = TimeSource.Monotonic.markNow() + backoff
            println(
                "RelayHostSessionWatcher: accepting relay session ${pending.sessionId} failed " +
                    "(attempt ${attempts.failures}/$MAX_SESSION_ATTEMPTS), next retry in ${backoff.inWholeSeconds}s: " +
                    (error.message ?: error::class.simpleName.orEmpty()),
            )
        }
    }

    private fun backoffFor(failures: Int): Duration = minOf(BACKOFF_BASE * (1 shl (failures - 1)), BACKOFF_CAP)

    private fun pruneSessionAttempts() {
        while (sessionAttempts.size > MAX_TRACKED_SESSIONS) {
            val oldest = sessionAttempts.keys.firstOrNull() ?: break
            sessionAttempts.remove(oldest)
        }
    }
}

/** Pass credentials with this connection, never through shared viewer/LAN host state. */
internal fun encodeRelayHostAuthorization(token: String, credential: String?): String =
    credential?.let { Json.encodeToString(RelayHostAuthorization(luminaHostAuth = 1, sessionToken = token, credential = it)) } ?: token

@Serializable
private data class RelayHostAuthorization(val luminaHostAuth: Int, val sessionToken: String, val credential: String)

/** Exponential retry cadence for a failing session accept: 2s, 4s, 8s… capped at 60s. */
private val BACKOFF_BASE: Duration = 2.seconds

private val BACKOFF_CAP: Duration = 60.seconds

private const val MAX_SESSION_ATTEMPTS = 5

private const val MAX_TRACKED_SESSIONS = 64
