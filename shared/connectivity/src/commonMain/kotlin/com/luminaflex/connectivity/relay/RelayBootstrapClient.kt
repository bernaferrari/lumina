package com.luminaflex.connectivity.relay

import com.luminaflex.domain.connectivity.RelayBootstrapResponse
import com.luminaflex.domain.repository.ConfigRepository
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import org.koin.core.annotation.Singleton

@Singleton
class RelayBootstrapClient(
    private val configRepository: ConfigRepository,
) {
    private val client = HttpClient {
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }
    }

    suspend fun fetch(baseUrl: String): RelayBootstrapResponse {
        val connectivity = configRepository.getConfig().connectivity
        val deviceId = connectivity.relayDeviceId
        val token = connectivity.relayDeviceToken
        // GET /v1/bootstrap is now device-authed. On first run / anonymous use there is
        // no device token yet, so the relay could only answer 401 — skip gracefully with
        // an empty response (callers keep their existing config) instead of forcing it.
        if (deviceId.isNullOrBlank() || token.isNullOrBlank()) {
            return RelayBootstrapResponse()
        }
        return client.get(relayAuthedUrl(baseUrl, "/v1/bootstrap", deviceId, token)).body()
    }
}
