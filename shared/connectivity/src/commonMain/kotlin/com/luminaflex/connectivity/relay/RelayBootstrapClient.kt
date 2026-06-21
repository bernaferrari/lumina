package com.luminaflex.connectivity.relay

import com.luminaflex.domain.connectivity.RelayBootstrapResponse
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import org.koin.core.annotation.Singleton

@Singleton
class RelayBootstrapClient {
    private val client = HttpClient {
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }
    }

    suspend fun fetch(baseUrl: String): RelayBootstrapResponse {
        val normalized = baseUrl.trim().trimEnd('/')
        return client.get("$normalized/v1/bootstrap").body()
    }
}