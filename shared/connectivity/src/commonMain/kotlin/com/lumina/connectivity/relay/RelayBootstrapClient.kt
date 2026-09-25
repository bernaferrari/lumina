package com.lumina.connectivity.relay

import com.lumina.domain.connectivity.RelayBootstrapResponse
import com.lumina.domain.repository.ConfigRepository
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import org.koin.core.annotation.Singleton

@Singleton
class RelayBootstrapClient(private val configRepository: ConfigRepository) {
    private val client = relayHttpClient()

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
        val auth = relayGetAuth(baseUrl, "/v1/bootstrap", deviceId, token)
        return relayServiceCall("bootstrap fetch") {
            client
                .get(auth.url) {
                    header(HttpHeaders.Authorization, auth.authorization)
                }.body()
        }
    }
}
