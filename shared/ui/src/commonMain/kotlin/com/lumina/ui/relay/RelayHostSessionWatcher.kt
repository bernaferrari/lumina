package com.lumina.ui.relay

import com.lumina.connectivity.relay.RelayDeviceRegistry
import com.lumina.domain.logging.LuminaLog
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.model.iceServersFromConfig
import com.lumina.domain.repository.ConfigRepository
import com.lumina.engine.rust.ConnectionFailureKind
import com.lumina.engine.rust.RustBridgeErrorMapping
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.ui.platform.isLocalHostRunning
import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_copy_private_invitation_while_sharing
import com.lumina.ui.res.pio_update_lumina_on_both_devices
import com.lumina.ui.res.pio_viewer_couldn_t_be_verified
import com.lumina.ui.res.pio_viewer_couldn_t_connect
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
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
    private var activeBridge: RustEngineBridge? = null
    private val _lastError = MutableStateFlow<UiText?>(null)
    val lastError = _lastError.asStateFlow()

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
        retireActiveSession()
        _lastError.value = null
        sessionAttempts.clear()
    }

    private suspend fun pollPendingSession() {
        if (!isLocalHostRunning()) {
            retireActiveSession()
            return
        }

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
        if (pending.sessionId == activeSessionId && activeBridge?.webrtcIsConnected() == true) return
        if (pending.agreedTransport != null && !pending.agreedTransport.equals("WEBRTC", ignoreCase = true)) return

        val attempts = sessionAttempts.getOrPut(pending.sessionId) { SessionAttempts() }
        pruneSessionAttempts()
        // Give up on a session the relay keeps offering but that never accepts,
        // and space retries out instead of hammering the bridge every 2s poll.
        if (attempts.failures >= MAX_SESSION_ATTEMPTS) return
        attempts.retryNotBefore?.let { if (it.hasNotPassedNow()) return }

        val iceServers = pending.iceServers.ifEmpty { config.connectivity.iceServersFromConfig() }
        val stunUrl = iceServers.takeIf { it.isNotEmpty() }?.let { Json.encodeToString(it) }

        var owner: RustEngineBridge? = null
        try {
            // Only the locally running capture owner can authorize this session.
            // Signaling credentials and relay-minted secrets are routing data.
            val authorization = rustBridge.hostRelayAuthorization(pending.sessionToken)
            owner = rustBridge.newViewerBridge()
            owner.initialize(
                sessionId = pending.sessionId,
                relayEndpoint = pending.relayEndpoint,
                capabilitiesJson = owner.serializeCapabilities(StreamQualityProfiles.hostCapability(), null, null),
            )
            owner.webrtcConnectHost(
                signalingUrl = pending.relayEndpoint,
                sessionId = pending.sessionId,
                sessionToken = authorization,
                stunUrl = stunUrl,
            )
            retireActiveSession()
            activeBridge = owner
            owner = null
            activeSessionId = pending.sessionId
            _lastError.value = null
            sessionAttempts.remove(pending.sessionId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val failure = RustBridgeErrorMapping.classify(error)
            _lastError.value = when (failure) {
                ConnectionFailureKind.Auth -> uiText(Res.string.pio_viewer_couldn_t_be_verified)
                is ConnectionFailureKind.Negotiation, ConnectionFailureKind.Unsupported ->
                    uiText(Res.string.pio_update_lumina_on_both_devices)
                ConnectionFailureKind.Timeout, ConnectionFailureKind.Unreachable, ConnectionFailureKind.Relay,
                ConnectionFailureKind.HostNotFound, ConnectionFailureKind.Refused, ConnectionFailureKind.Transient,
                ->
                    uiText(Res.string.pio_viewer_couldn_t_connect)
                else -> uiText(Res.string.pio_copy_private_invitation_while_sharing)
            }
            attempts.failures += 1
            val backoff = backoffFor(attempts.failures)
            attempts.retryNotBefore = TimeSource.Monotonic.markNow() + backoff
            LuminaLog.warn(
                "RelayHostSessionWatcher",
                "Viewer acceptance failed (attempt ${attempts.failures}/$MAX_SESSION_ATTEMPTS), " +
                    "retry in ${backoff.inWholeSeconds}s; category=${failure::class.simpleName}",
            )
        } finally {
            owner?.let { runCatching { it.disconnect() } }
        }
    }

    private fun retireActiveSession() {
        activeBridge?.let { runCatching { it.disconnect() } }
        activeBridge = null
        activeSessionId = null
    }

    private fun backoffFor(failures: Int): Duration = minOf(BACKOFF_BASE * (1 shl (failures - 1)), BACKOFF_CAP)

    private fun pruneSessionAttempts() {
        while (sessionAttempts.size > MAX_TRACKED_SESSIONS) {
            val oldest = sessionAttempts.keys.firstOrNull() ?: break
            sessionAttempts.remove(oldest)
        }
    }
}

/** Exponential retry cadence for a failing session accept: 2s, 4s, 8s… capped at 60s. */
private val BACKOFF_BASE: Duration = 2.seconds

private val BACKOFF_CAP: Duration = 60.seconds

private const val MAX_SESSION_ATTEMPTS = 5

private const val MAX_TRACKED_SESSIONS = 64
