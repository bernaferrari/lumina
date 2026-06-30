package com.luminaflex.connectivity.relay

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import com.luminaflex.domain.model.IceServerConfig
import com.luminaflex.domain.repository.ConfigRepository
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.koin.core.annotation.Singleton

interface RelayDeviceRegistry {
    suspend fun registerDevice(
        relayUrl: String,
        name: String,
        platform: String,
        deviceId: String? = null,
        hostCertB64: String? = null,
    ): RelayDeviceRegistration

    suspend fun connectToDevice(
        relayUrl: String,
        deviceId: String,
        password: String,
        transport: String? = null,
    ): RelayDeviceConnection

    /**
     * Rotates this device's relay password via `?rotate_password=true` on the
     * connect endpoint. Returns the freshly minted plaintext password (surfaced
     * once by the relay); the old credential is invalidated immediately.
     */
    suspend fun rotatePassword(
        relayUrl: String,
        deviceId: String,
        password: String,
    ): String

    suspend fun connectWithSupportCode(relayUrl: String, code: String): RelaySupportConnection

    suspend fun createSupportCode(relayUrl: String, deviceId: String, token: String): RelaySupportCode

    /**
     * Builds a shareable [com.luminaflex.domain.model.SessionInvitation] for *this*
     * device from the stored relay registration, minting a one-time support code
     * (best-effort) via [createSupportCode]. Reads relay url / device id / token /
     * password from config. Fails when the device is not registered with a relay.
     */
    suspend fun createInvitation(): Result<com.luminaflex.domain.model.SessionInvitation>

    suspend fun setDevicePinned(relayUrl: String, deviceId: String, token: String, pinned: Boolean)

    suspend fun listDevices(relayUrl: String): List<RelayDeviceInfo>

    suspend fun heartbeat(
        relayUrl: String,
        deviceId: String,
        token: String,
    ): Boolean

    suspend fun fetchPendingSession(
        relayUrl: String,
        deviceId: String,
        token: String,
    ): RelayPendingSession?
}

@Serializable
data class RelayDeviceRegistration(
    val deviceId: String,
    val password: String,
    val token: String,
    val name: String,
)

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
data class RelaySupportCode(
    val code: String,
    val expiresAt: Double = 0.0,
    val expiresInSec: Long = 0,
)

@Serializable
data class RelaySupportConnection(
    val deviceId: String,
    val sessionId: String,
    val token: String,
    val relayEndpoint: String,
    val hostCertB64: String? = null,
    val iceServers: List<IceServerConfig> = emptyList(),
)

@Serializable
private data class RelayDeviceListResponse(
    val devices: List<RelayDeviceInfo> = emptyList(),
)

@Serializable
private data class RelayHeartbeatResponse(
    val ok: Boolean = false,
)

@Singleton(binds = [RelayDeviceRegistry::class])
class KtorRelayDeviceRegistry(
    private val configRepository: ConfigRepository,
) : RelayDeviceRegistry {
    private val client = HttpClient {
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }
    }

    override suspend fun registerDevice(
        relayUrl: String,
        name: String,
        platform: String,
        deviceId: String?,
        hostCertB64: String?,
    ): RelayDeviceRegistration =
        client.post("$relayUrl/v1/devices/register") {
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

    override suspend fun connectToDevice(
        relayUrl: String,
        deviceId: String,
        password: String,
        transport: String?,
    ): RelayDeviceConnection =
        client.post("$relayUrl/v1/devices/connect") {
            contentType(ContentType.Application.Json)
            setBody(
                buildMap {
                    put("deviceId", deviceId)
                    put("password", password)
                    transport?.let { put("transport", it) }
                },
            )
        }.body()

    override suspend fun rotatePassword(
        relayUrl: String,
        deviceId: String,
        password: String,
    ): String {
        val connection: RelayDeviceConnection = client.post("$relayUrl/v1/devices/connect") {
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


    override suspend fun connectWithSupportCode(relayUrl: String, code: String): RelaySupportConnection =
        client.post("$relayUrl/v1/devices/support-connect") {
            contentType(ContentType.Application.Json)
            setBody(mapOf("code" to code.trim()))
        }.body()

    override suspend fun createSupportCode(relayUrl: String, deviceId: String, token: String): RelaySupportCode =
        client.post("$relayUrl/v1/devices/support-code") {
            contentType(ContentType.Application.Json)
            setBody(mapOf("deviceId" to deviceId, "token" to token))
        }.body()

    override suspend fun createInvitation(): Result<com.luminaflex.domain.model.SessionInvitation> = runCatching {
        val connectivity = configRepository.getConfig().connectivity
        val relayUrl = connectivity.relayUrl?.trim()?.takeIf { it.isNotEmpty() }
            ?: error("No relay URL configured")
        val deviceId = connectivity.relayDeviceId?.trim()?.takeIf { it.isNotEmpty() }
            ?: error("Device is not registered with the relay")
        val token = connectivity.relayDeviceToken?.trim()?.takeIf { it.isNotEmpty() }
            ?: error("Missing relay device token")
        // Support code is best-effort: a usable invitation only needs device id +
        // password, so a transient relay hiccup must not block sharing.
        val supportCode = runCatching { createSupportCode(relayUrl, deviceId, token).code }
            .getOrNull()
        com.luminaflex.domain.model.SessionInvitation(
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
        val response: RelayDeviceListResponse =
            client.get(relayAuthedUrl(relayUrl, "/v1/devices", deviceId, token)).body()
        return response.devices
    }

    override suspend fun heartbeat(
        relayUrl: String,
        deviceId: String,
        token: String,
    ): Boolean {
        val response: RelayHeartbeatResponse = client.post("$relayUrl/v1/devices/heartbeat") {
            contentType(ContentType.Application.Json)
            setBody(mapOf("deviceId" to deviceId, "token" to token))
        }.body()
        return response.ok
    }

    override suspend fun fetchPendingSession(
        relayUrl: String,
        deviceId: String,
        token: String,
    ): RelayPendingSession? = runCatching {
        client.get("$relayUrl/v1/devices/pending") {
            url {
                parameters.append("deviceId", deviceId)
                parameters.append("token", token)
            }
        }.body<RelayPendingSession>()
    }.getOrNull()
}

private val RELAY_DEVICE_ID_REGEX = Regex("^\\d{9}$")

fun isRelayDeviceId(hostId: String): Boolean = RELAY_DEVICE_ID_REGEX.matches(hostId.trim())