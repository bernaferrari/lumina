package com.luminaflex.connectivity.relay

import com.luminaflex.connectivity.RelaySession
import com.luminaflex.domain.repository.ConfigRepository
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.koin.core.annotation.Singleton

interface RelayClient {
    suspend fun connect(hostId: String, relayUrl: String): RelaySession
    suspend fun registerHost(hostId: String, relayUrl: String, publicKey: String): String
}

@Serializable
data class RelayConnectRequest(
    val hostId: String,
    val clientPublicKey: String,
)

@Serializable
data class RelayConnectResponse(
    val sessionId: String,
    val token: String,
)

@Singleton(binds = [RelayClient::class])
class KtorRelayClient(
    private val configRepository: ConfigRepository,
) : RelayClient {
    private val client = HttpClient {
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }
    }

    override suspend fun connect(hostId: String, relayUrl: String): RelaySession {
        val config = configRepository.getConfig()
        val clientPublicKey = config.connectivity.relayDeviceId?.takeIf { it.isNotBlank() }
            ?: error(
                "This device is not registered with the relay. " +
                    "Open LuminaFlex on the host device first so it can register, then try again.",
            )
        val response: RelayConnectResponse = client.post("$relayUrl/v1/sessions") {
            contentType(ContentType.Application.Json)
            setBody(RelayConnectRequest(hostId = hostId, clientPublicKey = clientPublicKey))
        }.body()
        return RelaySession(
            sessionId = response.sessionId,
            relayUrl = relayUrl,
            token = response.token,
        )
    }

    override suspend fun registerHost(hostId: String, relayUrl: String, publicKey: String): String {
        val response: RelayConnectResponse = client.post("$relayUrl/v1/hosts/register") {
            contentType(ContentType.Application.Json)
            setBody(mapOf("hostId" to hostId, "publicKey" to publicKey))
        }.body()
        return response.token
    }
}