package com.luminaflex.engine.sunshine

import io.ktor.client.HttpClient

/**
 * Engine selected per platform for Sunshine's local-network metadata endpoint.
 * Android uses CIO so this narrowly scoped client can reach hosts configured for
 * plain HTTP without weakening the application's global network policy.
 */
internal expect fun sunshineHttpClient(): HttpClient
