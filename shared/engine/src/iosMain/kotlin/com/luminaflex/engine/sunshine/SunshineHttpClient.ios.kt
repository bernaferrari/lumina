package com.luminaflex.engine.sunshine

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.HttpTimeout

internal actual fun sunshineHttpClient(): HttpClient = HttpClient(Darwin) {
    followRedirects = false
    install(HttpTimeout) {
        connectTimeoutMillis = SunshineProbe.REQUEST_TIMEOUT_MS
        requestTimeoutMillis = SunshineProbe.REQUEST_TIMEOUT_MS
        socketTimeoutMillis = SunshineProbe.REQUEST_TIMEOUT_MS
    }
}
