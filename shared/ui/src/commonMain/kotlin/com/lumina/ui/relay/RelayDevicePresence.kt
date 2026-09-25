package com.lumina.ui.relay

import com.lumina.connectivity.relay.RelayDeviceRegistry
import com.lumina.domain.model.HostOnlineStatus
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.repository.ConfigRepository
import com.lumina.engine.host.HostStatusChecker
import com.lumina.ui.platform.interactionLogPlatformId
import com.lumina.ui.platform.readHostCertBase64
import com.lumina.ui.platform.supportsHostMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.core.annotation.Named
import org.koin.core.annotation.Singleton
import kotlin.concurrent.Volatile

/**
 * Process-wide owner of this device's relay presence: registration of the
 * device identity, the 30s heartbeat that keeps it online, and the 15s poll
 * backing [hostStatuses]. Lives in a singleton because every HomeViewModel is
 * @Factory-scoped; keeping registration here guarantees one identity and one
 * poll loop per process regardless of how many view models are alive.
 */
@Singleton
class RelayDevicePresence(
    private val relayDeviceRegistry: RelayDeviceRegistry,
    private val configRepository: ConfigRepository,
    private val relayHostSessionWatcher: RelayHostSessionWatcher,
    @Named("main") parentScope: CoroutineScope,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + Job(parentScope.coroutineContext[Job]))
    private val registrationMutex = Mutex()
    private var heartbeatJob: Job? = null
    private var heartbeatCreds: Triple<String, String, String>? = null
    private var statusJob: Job? = null
    private var statusCreds: StatusCreds? = null

    /**
     * The identity last successfully registered with the relay. The config
     * collector calls [ensureRegistered] on every emission; when nothing changed
     * since the last successful register, the re-register POST is skipped.
     */
    private var registeredCreds: RegistrationCreds? = null

    /** Host ids shown on the home screen, refreshed by [refreshStatusPollHostIds]. */
    @Volatile
    private var statusHostIds: List<String> = emptyList()

    private val _hostStatuses = MutableStateFlow<Map<String, Boolean>>(emptyMap())

    /**
     * Authenticated reachability with the relay's last-seen metadata. An absent
     * entry means the current status is unknown; it is deliberately different
     * from a relay response that explicitly says a host is offline.
     */
    private val _hostReachability = MutableStateFlow<Map<String, HostOnlineStatus>>(emptyMap())

    val hostReachability: StateFlow<Map<String, HostOnlineStatus>> = _hostReachability.asStateFlow()

    /** Relay-derived online state keyed by host id (only relay device ids are polled). */
    val hostStatuses: StateFlow<Map<String, Boolean>> = _hostStatuses.asStateFlow()

    /**
     * Ensures this device has a relay identity (registering on first use) and
     * keeps it alive with heartbeats. The mutex is process-singleton scoped, so
     * concurrent callers — e.g. two freshly composed HomeViewModel instances —
     * can never both read an empty `relayDeviceId` and create duplicate
     * identities on the relay.
     */
    suspend fun ensureRegistered(): Result<Unit> = registrationMutex.withLock {
        // Always read inside the lock. A config observer and the setup flow can
        // request registration together; using either caller's stale snapshot
        // could create a second relay identity after the first request succeeds.
        val config = configRepository.getConfig()
        if (!supportsHostMode) {
            stopHeartbeat()
            return@withLock Result.success(Unit)
        }

        val relayUrl =
            config.connectivity.relayUrl
                ?.trim()
                ?.takeIf { it.isNotEmpty() } ?: run {
                stopHeartbeat()
                return@withLock Result.success(Unit)
            }

        val existingId = config.connectivity.relayDeviceId
        val existingToken = config.connectivity.relayDeviceToken
        val hostCertB64 = readHostCertBase64(config.viewer.hostCertPath)

        if (!existingId.isNullOrBlank() && !existingToken.isNullOrBlank()) {
            val creds = RegistrationCreds(relayUrl, existingId, existingToken, hostCertB64)
            // Re-registering an unchanged (url, id, token, cert) is a no-op on the
            // relay; only POST when something actually changed since the last
            // successful register (first use in this process, re-pairing, new relay).
            if (hostCertB64 != null && registeredCreds != creds) {
                try {
                    relayDeviceRegistry.registerDevice(
                        relayUrl = relayUrl,
                        name = config.connectivity.relayDeviceName ?: "Lumina device",
                        platform = interactionLogPlatformId,
                        deviceId = existingId,
                        hostCertB64 = hostCertB64,
                    )
                    registeredCreds = creds
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Best-effort refresh; the heartbeat keeps the identity alive.
                }
            }
            startHeartbeat(relayUrl, existingId, existingToken)
            return@withLock Result.success(Unit)
        }

        try {
            val registration =
                relayDeviceRegistry.registerDevice(
                    relayUrl = relayUrl,
                    name = config.connectivity.relayDeviceName ?: "Lumina device",
                    platform = interactionLogPlatformId,
                    deviceId = existingId,
                    hostCertB64 = hostCertB64,
                )
            configRepository.updateConfig { current ->
                current.copy(
                    connectivity =
                    current.connectivity.copy(
                        relayDeviceId = registration.deviceId,
                        relayDevicePassword =
                        registration.password.takeIf { it.isNotBlank() }
                            ?: current.connectivity.relayDevicePassword,
                        relayDeviceToken = registration.token,
                        relayDeviceName = registration.name,
                    ),
                )
            }
            if (config.connectivity.pinMyComputerOnRelay) {
                try {
                    relayDeviceRegistry.setDevicePinned(
                        relayUrl,
                        registration.deviceId,
                        registration.token,
                        pinned = true,
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Pinning is best-effort; the device still registers and heartbeats.
                }
            }
            registeredCreds = RegistrationCreds(relayUrl, registration.deviceId, registration.token, hostCertB64)
            startHeartbeat(relayUrl, registration.deviceId, registration.token)
            Result.success(Unit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Runs [block] under the same mutex as [ensureRegistered], so a credential
     * mutation (password rotation) can never interleave with a register/refresh
     * that is still reading the previous credential.
     */
    suspend fun <T> withRegistration(block: suspend () -> T): T = registrationMutex.withLock { block() }

    /**
     * Starts (or restarts) a background poll that refreshes [hostStatuses] from
     * the relay every [HOST_STATUS_POLL_MS]. Independent of host mode — a viewer
     * that is registered with the relay (own device id + token) can still check
     * whether its saved hosts are online. When the relay is unconfigured the
     * poll stops and the status map is cleared so stale dots don't linger.
     */
    fun startHostStatusPolling(config: LuminaConfig) {
        val relayUrl =
            config.connectivity.relayUrl
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        val deviceId =
            config.connectivity.relayDeviceId
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        val token =
            config.connectivity.relayDeviceToken
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        if (relayUrl == null || deviceId == null || token == null) {
            statusJob?.cancel()
            statusJob = null
            statusCreds = null
            clearHostStatus()
            return
        }
        val creds = StatusCreds(relayUrl, deviceId, token)
        if (creds == statusCreds) return // already polling with these credentials
        statusCreds = creds
        statusJob?.cancel()
        val checker = HostStatusChecker(relayUrl, deviceId, token)
        statusJob =
            scope.launch {
                while (isActive) {
                    if (statusHostIds.isNotEmpty()) {
                        runCatching { checker.checkAll(statusHostIds) }
                            .onSuccess { result ->
                                val snapshot = relayPresenceSnapshot(Result.success(result))
                                _hostReachability.value = snapshot.reachability
                                _hostStatuses.value = snapshot.legacyOnline
                            }.onFailure {
                                // A failed authenticated probe must not leave the
                                // previous online value looking current. Preserve
                                // saved hosts, but make their reachability unknown.
                                clearHostStatus()
                            }
                    }
                    delay(HOST_STATUS_POLL_MS)
                }
            }
    }

    /** Supplies the current home-screen host ids to the status poll. */
    fun refreshStatusPollHostIds(hostIds: List<String>) {
        statusHostIds = hostIds.distinct()
        if (statusHostIds.isEmpty()) {
            clearHostStatus()
        } else {
            _hostReachability.value = _hostReachability.value.filterKeys(statusHostIds::contains)
            _hostStatuses.value = _hostStatuses.value.filterKeys(statusHostIds::contains)
        }
    }

    private fun clearHostStatus() {
        _hostReachability.value = emptyMap()
        _hostStatuses.value = emptyMap()
    }

    /** Stops heartbeat + watcher when the relay is cleared or host mode is off. */
    fun clearPresence() {
        stopHeartbeat()
        statusJob?.cancel()
        statusJob = null
        statusCreds = null
        clearHostStatus()
    }

    private fun stopHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = null
        heartbeatCreds = null
        relayHostSessionWatcher.stop()
    }

    private fun startHeartbeat(relayUrl: String, deviceId: String, token: String) {
        if (token.isBlank()) return
        // Mirrors the statusCreds equality guard: an identical heartbeat is
        // already running, so restarting it would only churn the watcher.
        val creds = Triple(relayUrl, deviceId, token)
        if (heartbeatJob?.isActive == true && creds == heartbeatCreds) return
        heartbeatCreds = creds
        heartbeatJob?.cancel()
        relayHostSessionWatcher.start(scope)
        heartbeatJob =
            scope.launch {
                while (isActive) {
                    runCatching {
                        relayDeviceRegistry.heartbeat(relayUrl, deviceId, token)
                    }
                    delay(30_000)
                }
            }
    }
}

/** Credentials used to authenticate the relay status poll; a change restarts the poll. */
private data class StatusCreds(val relayUrl: String, val deviceId: String, val token: String)

/** Identity last successfully registered with the relay. */
private data class RegistrationCreds(val relayUrl: String, val deviceId: String, val token: String, val hostCertB64: String?)

/** How often [RelayDevicePresence.hostStatuses] is refreshed from the relay. */
private const val HOST_STATUS_POLL_MS: Long = 15_000L

/** The legacy boolean map remains available while the richer state is adopted. */
internal data class RelayPresenceSnapshot(val reachability: Map<String, HostOnlineStatus>, val legacyOnline: Map<String, Boolean>)

internal fun relayPresenceSnapshot(probe: Result<Map<String, HostOnlineStatus>>): RelayPresenceSnapshot = probe.fold(
    onSuccess = { result ->
        RelayPresenceSnapshot(
            reachability = result,
            legacyOnline = result.mapValues { (_, status) -> status.online },
        )
    },
    onFailure = {
        RelayPresenceSnapshot(emptyMap(), emptyMap())
    },
)
