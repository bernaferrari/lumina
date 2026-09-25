package com.lumina.engine.host

import com.lumina.domain.model.HostOnlineStatus
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.url
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock

/**
 * Resolves relay-derived [HostOnlineStatus] for one or more hosts by querying the
 * relay's authenticated `GET /v1/devices` endpoint, which returns every device the
 * caller may see that has a recent heartbeat.
 *
 * The viewer must be registered with the relay (its own device id + token) to call
 * `/v1/devices`. When [deviceId] / [token] are absent the checker degrades
 * gracefully — reporting every host offline rather than forcing a 401 — mirroring
 * the behaviour of the relay device registry on first run.
 *
 * Results are cached for [cacheTtlMs] (default 10s) so a burst of per-card lookups
 * produces a single relay round-trip instead of hammering the relay.
 *
 * The JSON contract, the absent→offline mapping, and the cache-freshness rule are
 * extracted as pure [parseRelayDevices] / [resolveStatuses] / [isCacheFresh]
 * functions so they can be unit-tested without an HTTP layer (the engine module's
 * commonTest only ships `kotlin-test`).
 *
 * @param relayBaseUrl Relay origin, e.g. `https://relay.example.com`.
 * @param deviceId     This viewer's relay device id (used to authorize the request).
 * @param token        This viewer's relay device token (used to authorize the request).
 * @param httpClient   Optional client; tests inject a stub. In production a default
 *                     client is created lazily and reused for the checker's lifetime.
 * @param nowEpochMs   Wall clock in epoch milliseconds (injectable for deterministic tests).
 * @param cacheTtlMs   How long a fetched device list is served without re-querying the relay.
 */
class HostStatusChecker(
    val relayBaseUrl: String,
    val deviceId: String? = null,
    val token: String? = null,
    httpClient: HttpClient? = null,
    private val nowEpochMs: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val cacheTtlMs: Long = DEFAULT_CACHE_TTL_MS,
) {
    private val client = httpClient ?: HttpClient {
        // Same policy as RelayHttp.relayHttpClient() in the connectivity module (the
        // engine module does not depend on it, so the config is duplicated inline):
        // a status poll must never hang on a half-open connection.
        install(HttpTimeout) {
            connectTimeoutMillis = 5_000
            requestTimeoutMillis = 20_000
            socketTimeoutMillis = 20_000
        }
    }

    private val mutex = Mutex()
    private var cache: CachedDevices? = null

    /** Status for a single [hostId]. */
    suspend fun checkStatus(hostId: String): HostOnlineStatus = checkAll(listOf(hostId)).getValue(hostId)

    /**
     * Batch status lookup. Issues at most one relay request per [cacheTtlMs] window;
     * every requested id absent from the relay's device list is reported offline.
     */
    suspend fun checkAll(hostIds: List<String>): Map<String, HostOnlineStatus> = resolveStatuses(fetchAll(), hostIds)

    /** Serves the cached device map when fresh, otherwise refetches under a lock. */
    private suspend fun fetchAll(): Map<String, HostOnlineStatus> = mutex.withLock {
        val now = nowEpochMs()
        cache?.let { existing ->
            if (isCacheFresh(existing.fetchedAt, now, cacheTtlMs)) return@withLock existing.entries
        }
        val entries = fetchDevices()
        cache = CachedDevices(entries, now)
        entries
    }

    private suspend fun fetchDevices(): Map<String, HostOnlineStatus> {
        val deviceId = deviceId?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyMap()
        val token = token?.trim()?.takeIf { it.isNotEmpty() } ?: return emptyMap()
        val base = relayBaseUrl.trim().trimEnd('/')
        val body: String =
            client
                .get("$base/v1/devices") {
                    url {
                        parameters.append("deviceId", deviceId)
                        parameters.append("token", token)
                    }
                }.body()
        return parseRelayDevices(body)
    }

    private class CachedDevices(val entries: Map<String, HostOnlineStatus>, val fetchedAt: Long)

    companion object {
        const val DEFAULT_CACHE_TTL_MS: Long = 10_000L
    }
}

/**
 * Parses the relay's `GET /v1/devices` JSON (`{ "devices": [...] }`) into a host-id
 * keyed status map. Relay `lastSeen` is epoch seconds (f64); it is exposed as epoch
 * millis, with `0`/missing treated as unknown. Unknown fields are ignored so the
 * contract stays forward-compatible.
 */
private val RELAY_JSON = Json { ignoreUnknownKeys = true }

internal fun parseRelayDevices(json: String): Map<String, HostOnlineStatus> {
    val response = RELAY_JSON.decodeFromString<RelayDeviceListResponse>(json)
    return response.devices.associateBy(
        keySelector = RelayDeviceItem::id,
        valueTransform = { device ->
            HostOnlineStatus(
                hostId = device.id,
                online = device.online,
                lastSeenEpochMs =
                if (device.lastSeen > 0.0) {
                    (device.lastSeen * MILLIS_PER_SECOND).toLong()
                } else {
                    null
                },
            )
        },
    )
}

/**
 * Maps a fetched device map onto the requested ids; any id the relay did not
 * report is offline with no last-seen.
 */
internal fun resolveStatuses(deviceMap: Map<String, HostOnlineStatus>, hostIds: List<String>): Map<String, HostOnlineStatus> =
    hostIds.associateWith { id ->
        deviceMap[id] ?: HostOnlineStatus(hostId = id, online = false, lastSeenEpochMs = null)
    }

/** A cache entry is fresh while it is strictly younger than [ttlMs]. */
internal fun isCacheFresh(fetchedAt: Long, now: Long, ttlMs: Long): Boolean = now - fetchedAt < ttlMs

private const val MILLIS_PER_SECOND = 1_000L

/** One entry from the relay's `GET /v1/devices` response. */
@Serializable
private data class RelayDeviceItem(val id: String, val online: Boolean = false, val lastSeen: Double = 0.0)

/** Shape of `{ "devices": [...] }` returned by `GET /v1/devices`. */
@Serializable
private data class RelayDeviceListResponse(val devices: List<RelayDeviceItem> = emptyList())
