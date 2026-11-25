package com.lumina.connectivity.relay

import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.repository.ConfigRepository
import com.sun.net.httpserver.HttpServer
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Maps relay HTTP failures onto the typed failure classes produced at the
 * [KtorRelayClient]/[KtorRelayDeviceRegistry] boundary ([relayServiceCall]):
 * 401/403 -> [RelayAuthException], 5xx (and other 4xx refusals) ->
 * [RelayServerException], transport/timeout -> [RelayConnectivityException].
 *
 * Status mapping is driven through the production client config
 * ([relayHttpClient] with `expectSuccess = true`) over an injected
 * [MockEngine]; one loopback test repeats the 401 case over the real CIO
 * engine, and the unreachable-relay case uses a real closed port — the
 * deterministic transport-level failure.
 */
class RelayClientErrorMappingTest {
    @Test
    fun unauthorizedConnectMapsToTypedAuthFailure() = runBlocking {
        val config = errorMappingConfig()
        val registry = KtorRelayDeviceRegistry(config, httpClientEngine = statusEngine(HttpStatusCode.Unauthorized))
        val failure = assertFailsWith<RelayAuthException> {
            KtorRelayClient(config, registry).connect("123456789", "http://relay.test")
        }
        assertEquals(401, (failure.cause as ClientRequestException).response.status.value)
        assertTrue(!failure.retryable)
    }

    @Test
    fun forbiddenConnectMapsToTypedAuthFailure() = runBlocking {
        val config = errorMappingConfig()
        val registry = KtorRelayDeviceRegistry(config, httpClientEngine = statusEngine(HttpStatusCode.Forbidden))
        val failure = assertFailsWith<RelayAuthException> {
            KtorRelayClient(config, registry).connect("123456789", "http://relay.test")
        }
        assertEquals(403, (failure.cause as ClientRequestException).response.status.value)
        assertTrue(!failure.retryable)
    }

    @Test
    fun relayServerErrorMapsToTypedServerError() = runBlocking {
        val config = errorMappingConfig()
        val registry = KtorRelayDeviceRegistry(config, httpClientEngine = statusEngine(HttpStatusCode.InternalServerError))
        val failure = assertFailsWith<RelayServerException> {
            KtorRelayClient(config, registry).connect("123456789", "http://relay.test")
        }
        assertEquals(500, (failure.cause as io.ktor.client.plugins.ServerResponseException).response.status.value)
        assertTrue(failure.retryable)
    }

    @Test
    fun otherClientRefusalsMapToTypedServerError() = runBlocking {
        // A 429 is relay-side (rate limit), not a credentials problem: retrying
        // with different credentials cannot help, so it must not surface as auth.
        val config = errorMappingConfig()
        val registry = KtorRelayDeviceRegistry(config, httpClientEngine = statusEngine(HttpStatusCode.TooManyRequests))
        val failure = assertFailsWith<RelayServerException> {
            KtorRelayClient(config, registry).connect("123456789", "http://relay.test")
        }
        assertEquals(429, (failure.cause as ClientRequestException).response.status.value)
        assertTrue(failure.retryable)
    }

    @Test
    fun requestTimeoutMapsToTypedConnectivityFailure() {
        val mapped =
            HttpRequestTimeoutException("http://relay.test/v1/devices/connect", 20_000L, null)
                .toRelayServiceException("device connect")
        assertTrue(mapped is RelayConnectivityException, "expected a connectivity failure, got: $mapped")
        assertTrue(mapped.retryable)
    }

    @Test
    fun unknownFailuresPassThroughUnmapped() {
        val raw = IllegalStateException("boom")
        assertEquals(raw, raw.toRelayServiceException("device connect"))
    }

    @Test
    fun endToEndLoopbackUnauthorizedMapsToTypedAuthFailure() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/devices/connect") { exchange ->
            val bytes = """{"error":"unauthorized"}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(401, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            val config = errorMappingConfig(url)
            val registry = KtorRelayDeviceRegistry(config)
            val failure = assertFailsWith<RelayAuthException> { KtorRelayClient(config, registry).connect("123456789", url) }
            assertEquals(401, (failure.cause as ClientRequestException).response.status.value)
            assertTrue(!failure.retryable)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun unreachableRelayMapsToTypedConnectivityFailure() = runBlocking {
        // Reserve then close a port so nothing is listening on it.
        val url = "http://127.0.0.1:${ServerSocket(0).use { it.localPort }}"
        val config = errorMappingConfig(url)
        val registry = KtorRelayDeviceRegistry(config)
        val failure = assertFailsWith<RelayConnectivityException> {
            KtorRelayClient(config, registry).connect("123456789", url)
        }
        assertTrue(failure.cause is IOException, "the transport failure is preserved as the cause")
        assertTrue(failure.retryable)
    }

    /** Serves the real relay's error-body shape (`{"error": ...}`) with the given status. */
    private fun statusEngine(status: HttpStatusCode): MockEngine = MockEngine {
        respond(
            """{"error":"${status.value}"}""",
            status,
            headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
        )
    }

    private fun errorMappingConfig(url: String = "http://relay.test"): ConfigRepository = ErrorMappingTestConfig(
        LuminaConfig().let {
            it.copy(
                connectivity = it.connectivity.copy(relayUrl = url),
                viewer = it.viewer.copy(
                    relayConnectPassword = "device-password",
                    relayConnectDeviceId = "123456789",
                    relayConnectUrl = url,
                ),
            )
        },
    )
}

private class ErrorMappingTestConfig(initial: LuminaConfig) : ConfigRepository {
    private val flow = MutableStateFlow(initial)
    override fun observeConfig() = flow
    override suspend fun getConfig() = flow.value
    override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
        flow.value = transform(flow.value)
    }
    override suspend fun loadFromYaml(yaml: String) = flow.value
    override suspend fun exportToYaml() = ""
}
