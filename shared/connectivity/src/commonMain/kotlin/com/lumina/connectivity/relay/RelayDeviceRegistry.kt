package com.lumina.connectivity.relay

import com.lumina.domain.model.IceServerConfig
import com.lumina.domain.repository.ConfigRepository
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import org.koin.core.annotation.Singleton
import kotlin.time.TimeSource

interface RelayDeviceRegistry {
    suspend fun registerDevice(
        relayUrl: String,
        name: String,
        platform: String,
        deviceId: String? = null,
        hostCertB64: String? = null,
    ): RelayDeviceRegistration

    suspend fun connectToDevice(relayUrl: String, deviceId: String, password: String, transport: String? = null): RelayDeviceConnection

    /**
     * Rotates this device's relay password via `?rotate_password=true` on the
     * connect endpoint. Returns the freshly minted plaintext password (surfaced
     * once by the relay); the old credential is invalidated immediately.
     */
    suspend fun rotatePassword(relayUrl: String, deviceId: String, password: String): String

    suspend fun connectWithSupportCode(relayUrl: String, code: String): RelaySupportConnection

    /** Transfers the already-authorized one-time session to the viewer exactly once. */
    suspend fun takeSupportConnection(relayUrl: String, deviceId: String): RelaySupportConnection? = null

    suspend fun createSupportCode(relayUrl: String, deviceId: String, token: String): RelaySupportCode

    /**
     * Builds a shareable [com.lumina.domain.model.SessionInvitation] for *this*
     * device from the stored relay registration, minting a one-time support code
     * (best-effort) via [createSupportCode]. Reads relay url / device id / token /
     * password from config. Fails when the device is not registered with a relay.
     */
    suspend fun createInvitation(): Result<com.lumina.domain.model.SessionInvitation>

    suspend fun setDevicePinned(relayUrl: String, deviceId: String, token: String, pinned: Boolean)

    suspend fun listDevices(relayUrl: String): List<RelayDeviceInfo>

    suspend fun heartbeat(relayUrl: String, deviceId: String, token: String): Boolean

    suspend fun fetchPendingSession(relayUrl: String, deviceId: String, token: String): RelayPendingSession?
}

@Serializable
data class RelayDeviceRegistration(val deviceId: String, val password: String, val token: String, val name: String)

@Serializable
data class RelayDeviceConnection(
    val sessionId: String,
    val token: String,
    val relayEndpoint: String,
    val hostCertB64: String? = null,
    val iceServers: List<IceServerConfig> = emptyList(),
    val agreedTransport: String? = null,
    /** Set only when the connect request passed `?rotate_password=true`. */
    val newPassword: String? = null,
)

@Serializable
data class RelayPendingSession(
    val sessionId: String,
    val sessionToken: String,
    val relayEndpoint: String,
    val iceServers: List<IceServerConfig> = emptyList(),
    val agreedTransport: String? = null,
    val e2eeSecret: String? = null,
)

@Serializable
data class RelayDeviceInfo(
    val id: String,
    val name: String,
    val platform: String,
    val lastSeen: Double = 0.0,
    val online: Boolean = false,
    val pinned: Boolean = false,
)

@Serializable
data class RelaySupportCode(val code: String, val expiresAt: Double = 0.0, val expiresInSec: Long = 0)

@Serializable
data class RelaySupportConnection(
    val deviceId: String,
    val sessionId: String,
    val token: String,
    val relayEndpoint: String,
    val hostCertB64: String? = null,
    val iceServers: List<IceServerConfig> = emptyList(),
    val sessionSecret: String? = null,
    val agreedTransport: String? = null,
)

@Serializable
private data class RelayDeviceListResponse(val devices: List<RelayDeviceInfo> = emptyList())

@Serializable
private data class RelayHeartbeatResponse(val ok: Boolean = false)

@Singleton(binds = [RelayDeviceRegistry::class])
class KtorRelayDeviceRegistry(private val configRepository: ConfigRepository) : RelayDeviceRegistry {
    private val client = relayHttpClient()
    private val supportMutex = Mutex()
    private val pendingSupport = mutableMapOf<Pair<String, String>, Pair<TimeSource.Monotonic.ValueTimeMark, RelaySupportConnection>>()

    /**
     * Last support code minted per relay URL, with the device it authorized. Kept
     * for [SUPPORT_CODE_RETRY_WINDOW_SECONDS] so a viewer whose one-time handoff
     * was already consumed (or expired) by a failed attempt can mint a fresh
     * handoff by re-running the support-code connect once instead of failing with
     * "Relay device password required".
     */
    private val lastSupportCodes = mutableMapOf<String, SupportCodeMint>()

    override suspend fun registerDevice(
        relayUrl: String,
        name: String,
        platform: String,
        deviceId: String?,
        hostCertB64: String?,
    ): RelayDeviceRegistration = client
        .post("$relayUrl/v1/devices/register") {
            contentType(ContentType.Application.Json)
            setBody(
                buildMap {
                    put("name", name)
                    put("platform", platform)
                    deviceId?.let { put("deviceId", it) }
                    hostCertB64?.let { put("hostCertB64", it) }
                },
            )
        }.body()

    override suspend fun connectToDevice(relayUrl: String, deviceId: String, password: String, transport: String?): RelayDeviceConnection =
        client
            .post("$relayUrl/v1/devices/connect") {
                contentType(ContentType.Application.Json)
                setBody(
                    buildMap {
                        put("deviceId", deviceId)
                        put("password", password)
                        transport?.let { put("transport", it) }
                    },
                )
            }.body()

    override suspend fun rotatePassword(relayUrl: String, deviceId: String, password: String): String {
        val connection: RelayDeviceConnection =
            client
                .post("$relayUrl/v1/devices/connect") {
                    parameter("rotate_password", "true")
                    contentType(ContentType.Application.Json)
                    setBody(
                        buildMap {
                            put("deviceId", deviceId)
                            put("password", password)
                        },
                    )
                }.body()
        return connection.newPassword
            ?: error("Relay did not return a rotated password")
    }

    override suspend fun connectWithSupportCode(relayUrl: String, code: String): RelaySupportConnection {
        val connection = client.post("$relayUrl/v1/devices/support-connect") {
            contentType(ContentType.Application.Json)
            setBody(mapOf("code" to code.trim()))
        }.body<RelaySupportConnection>()
        supportMutex.withLock {
            pendingSupport.entries.removeAll { it.value.first.elapsedNow().inWholeSeconds >= SUPPORT_HANDOFF_TTL_SECONDS }
            if (pendingSupport.size >= MAX_PENDING_SUPPORT) pendingSupport.remove(pendingSupport.keys.first())
            pendingSupport[relayUrl.trimEnd('/') to connection.deviceId] = TimeSource.Monotonic.markNow() to connection
            lastSupportCodes[relayUrl.trimEnd('/')] = SupportCodeMint(TimeSource.Monotonic.markNow(), code.trim(), connection.deviceId)
        }
        return connection
    }

    override suspend fun takeSupportConnection(relayUrl: String, deviceId: String): RelaySupportConnection? {
        val handoff = supportMutex.withLock {
            pendingSupport.entries.removeAll { it.value.first.elapsedNow().inWholeSeconds >= SUPPORT_HANDOFF_TTL_SECONDS }
            pendingSupport.remove(relayUrl.trimEnd('/') to deviceId)?.second
        }
        if (handoff != null) return handoff
        // A one-time handoff can be consumed by a first resolve that later fails,
        // or expire while the viewer is still negotiating. Within a short window
        // the support code itself is still valid, so mint a fresh handoff by
        // re-running the support-code connect — scoped to the device the code
        // authorized so an unrelated device id never triggers a mint.
        val mint = supportMutex.withLock {
            lastSupportCodes[relayUrl.trimEnd('/')]?.takeIf { mint ->
                mint.deviceId == deviceId &&
                    mint.mintedAt.elapsedNow().inWholeSeconds < SUPPORT_CODE_RETRY_WINDOW_SECONDS
            }
        } ?: return null
        return try {
            val connection = connectWithSupportCode(relayUrl, mint.code)
            if (connection.deviceId == deviceId) connection else null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    override suspend fun createSupportCode(relayUrl: String, deviceId: String, token: String): RelaySupportCode = client
        .post("$relayUrl/v1/devices/support-code") {
            contentType(ContentType.Application.Json)
            setBody(mapOf("deviceId" to deviceId, "token" to token))
        }.body()

    override suspend fun createInvitation(): Result<com.lumina.domain.model.SessionInvitation> = runCatching {
        val connectivity = configRepository.getConfig().connectivity
        val relayUrl =
            connectivity.relayUrl?.trim()?.takeIf { it.isNotEmpty() }
                ?: error("No relay URL configured")
        val deviceId =
            connectivity.relayDeviceId?.trim()?.takeIf { it.isNotEmpty() }
                ?: error("Device is not registered with the relay")
        val token =
            connectivity.relayDeviceToken?.trim()?.takeIf { it.isNotEmpty() }
                ?: error("Missing relay device token")
        // The support code is the only credential carried by shared links
        // (the device password is never embedded), so a link without one is
        // unusable — surface relay failures instead of degrading to a dead link.
        val supportCode =
            createSupportCode(relayUrl, deviceId, token).code
        com.lumina.domain.model.SessionInvitation(
            deviceId = deviceId,
            password = connectivity.relayDevicePassword?.takeIf { it.isNotBlank() },
            relayUrl = relayUrl,
            supportCode = supportCode,
        )
    }

    override suspend fun setDevicePinned(relayUrl: String, deviceId: String, token: String, pinned: Boolean) {
        client.post("$relayUrl/v1/devices/$deviceId/pin") {
            contentType(ContentType.Application.Json)
            setBody(mapOf("token" to token, "pinned" to pinned))
        }
    }

    override suspend fun listDevices(relayUrl: String): List<RelayDeviceInfo> {
        val connectivity = configRepository.getConfig().connectivity
        val deviceId = connectivity.relayDeviceId?.trim()?.takeIf { it.isNotEmpty() }
        val token = connectivity.relayDeviceToken?.trim()?.takeIf { it.isNotEmpty() }
        // GET /v1/devices is now device-authed; with no device token yet (first run /
        // anonymous) skip gracefully with an empty list rather than forcing a 401.
        if (deviceId == null || token == null) return emptyList()
        val auth = relayGetAuth(relayUrl, "/v1/devices", deviceId, token)
        val response: RelayDeviceListResponse =
            client
                .get(auth.url) {
                    header(HttpHeaders.Authorization, auth.authorization)
                }.body()
        return response.devices
    }

    override suspend fun heartbeat(relayUrl: String, deviceId: String, token: String): Boolean {
        val response: RelayHeartbeatResponse =
            client
                .post("$relayUrl/v1/devices/heartbeat") {
                    contentType(ContentType.Application.Json)
                    setBody(mapOf("deviceId" to deviceId, "token" to token))
                }.body()
        return response.ok
    }

    override suspend fun fetchPendingSession(relayUrl: String, deviceId: String, token: String): RelayPendingSession? = runCatching {
        client
            .get("$relayUrl/v1/devices/pending") {
                url {
                    parameters.append("deviceId", deviceId)
                    parameters.append("token", token)
                }
            }.body<RelayPendingSession>()
    }.getOrNull()
}

/** A support code remembered briefly so an interrupted handoff can be re-minted. */
private class SupportCodeMint(val mintedAt: TimeSource.Monotonic.ValueTimeMark, val code: String, val deviceId: String)

private val RELAY_DEVICE_ID_REGEX = Regex("^\\d{9}$")

/** How long a one-time support-code handoff stays claimable by the viewer. */
private const val SUPPORT_HANDOFF_TTL_SECONDS: Long = 300

/** Window after a support-code connect within which the code can be replayed once. */
private const val SUPPORT_CODE_RETRY_WINDOW_SECONDS: Long = 120

private const val MAX_PENDING_SUPPORT = 8

fun isRelayDeviceId(hostId: String): Boolean = RELAY_DEVICE_ID_REGEX.matches(hostId.trim())
