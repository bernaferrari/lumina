package com.luminaflex.engine.sunshine

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout

internal actual fun sunshineHttpClient(): HttpClient = HttpClient(CIO) {
    followRedirects = false
    install(HttpTimeout) {
        connectTimeoutMillis = SunshineProbe.REQUEST_TIMEOUT_MS
        requestTimeoutMillis = SunshineProbe.REQUEST_TIMEOUT_MS
        socketTimeoutMillis = SunshineProbe.REQUEST_TIMEOUT_MS
    }
}
