package com.lumina.connectivity.relay

import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.repository.ConfigRepository
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The relay rotates a device password only for the device owner's registration token. */
class RelayPasswordRotationTest {
    @Test
    fun rotationSendsTheDeviceOwnerToken() = runBlocking {
        val seen = mutableListOf<String?>()
        val engine = MockEngine { request ->
            seen += request.headers[HttpHeaders.Authorization]
            respond(
                """{"sessionId":"s","token":"t","relayEndpoint":"http://relay.test","newPassword":"fresh-password"}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }
        val registry = KtorRelayDeviceRegistry(rotationConfig(token = "owner-token"), httpClientEngine = engine)

        val rotated = registry.rotatePassword("http://relay.test", "123456789", "old-password")

        assertEquals("fresh-password", rotated)
        assertEquals(listOf<String?>("Bearer owner-token"), seen)
    }

    @Test
    fun rotationWithoutTheOwnerTokenIsRefusedLocally() = runBlocking {
        var requests = 0
        val engine = MockEngine {
            requests += 1
            respond("{}", HttpStatusCode.OK)
        }
        val registry = KtorRelayDeviceRegistry(rotationConfig(token = null), httpClientEngine = engine)

        val failure = assertFailsWith<Throwable> {
            registry.rotatePassword("http://relay.test", "123456789", "old-password")
        }

        assertTrue(failure.message.orEmpty().isNotBlank())
        assertEquals(0, requests, "a viewer-style rotation without the owner token never reaches the relay")
    }

    private fun rotationConfig(token: String?): ConfigRepository = RotationTestConfig(
        LuminaConfig().let {
            it.copy(
                connectivity = it.connectivity.copy(
                    relayUrl = "http://relay.test",
                    relayDeviceId = "123456789",
                    relayDeviceToken = token,
                ),
            )
        },
    )
}

private class RotationTestConfig(initial: LuminaConfig) : ConfigRepository {
    private val flow = MutableStateFlow(initial)
    override fun observeConfig() = flow
    override suspend fun getConfig() = flow.value
    override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
        flow.value = transform(flow.value)
    }
    override suspend fun loadFromYaml(yaml: String) = flow.value
    override suspend fun exportToYaml() = ""
}
