package com.lumina.connectivity.pairing

import com.lumina.connectivity.registry.HostRegistry
import com.lumina.connectivity.relay.KtorRelayDeviceRegistry
import com.lumina.connectivity.resolver.DefaultHostEndpointResolver
import com.lumina.connectivity.tailscale.TailscaleProbe
import com.lumina.connectivity.usecase.ConnectToHostUseCase
import com.lumina.connectivity.wireguard.WireGuardProbe
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.DeviceTrustPermission
import com.lumina.domain.model.DeviceTrustRecord
import com.lumina.domain.model.DeviceTrustStatus
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.PairingAuthorityKind
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.model.TransportPreference
import com.lumina.domain.model.TransportType
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.repository.DeviceTrustRepository
import com.lumina.domain.usecase.NegotiateCapabilitiesUseCase
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Real route HTTP with the production parser/resolver/negotiator; media is a separate physical gate. */
class BrowserScreenJourneyTest {
    @Test
    fun browserRouteSendsOnlyItsSupportCodeAndKeepsItsIndependentViewOnlyAuthority() = runBlocking {
        withRelay { fixture ->
            val session = fixture.connect()
            assertEquals(listOf("code"), Json.parseToJsonElement(fixture.requests.single()).jsonObject.keys.toList())
            assertEquals("123456", Json.parseToJsonElement(fixture.requests.single()).jsonObject.getValue("code").jsonPrimitive.content)
            assertFalse(fixture.requests.joinToString().contains(BROWSER_INVITATION_TEST_KEY))
            assertEquals(BROWSER_INVITATION_TEST_KEY, session.e2eeCredential)
            assertEquals("route-session-token", session.relayToken)
            assertEquals(PairingAuthorityKind.BROWSER_SCREEN, session.pairingAuthority)
            assertEquals(TransportType.WEBRTC, session.agreed.transport)
            assertNull(session.certPath)
            assertNull(session.hostCertB64)
            assertFalse(session.agreed.bidirectionalAudio)
            assertFalse(session.agreed.fileTransfer)
            assertFalse(session.agreed.clipboardFiles)
            assertFalse(session.agreed.collaboration)
            assertFalse(session.toString().contains(BROWSER_INVITATION_TEST_KEY))
            assertFalse(session.toString().contains(session.relayToken!!))
        }
    }

    @Test
    fun unconfirmedRevokedOrElevatedBrowserGrantCannotConsumeRoutingAuthorization() = runBlocking {
        withRelay { fixture ->
            for (record in listOf(
                fixture.record.copy(status = DeviceTrustStatus.REVOKED),
                fixture.record.copy(permissions = setOf(DeviceTrustPermission.VIEW, DeviceTrustPermission.INPUT)),
                fixture.record.copy(deviceId = "another-device"),
            )) {
                fixture.trust.record = record
                assertFailsWith<IllegalArgumentException> { fixture.connect() }
            }
            fixture.trust.record = fixture.record
            fixture.trust.credential = "relay-known-secret"
            assertFailsWith<IllegalArgumentException> { fixture.connect() }
            assertTrue(fixture.requests.isEmpty())
        }
    }

    @Test
    fun expiredWrongDeviceOrRedirectedRoutingNeverCreatesAUsableSession() = runBlocking {
        withRelay { fixture ->
            fixture.status = 401
            fixture.response = """{"error":"support code expired"}"""
            assertTrue(runCatching { fixture.connect() }.isFailure)
            fixture.status = 200
            fixture.response = fixture.validResponse.replace("123456789", "987654321")
            assertFailsWith<IllegalArgumentException> { fixture.connect() }
            fixture.response = fixture.validResponse.replace(fixture.origin, "https://untrusted.example.test")
            assertFailsWith<IllegalArgumentException> { fixture.connect() }
            assertFalse(fixture.requests.joinToString().contains(BROWSER_INVITATION_TEST_KEY))
        }
    }

    private suspend fun withRelay(body: suspend (RelayFixture) -> Unit) {
        val fixture = RelayFixture()
        try {
            body(fixture)
        } finally {
            fixture.server.stop(0)
        }
    }

    private class RelayFixture {
        val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val origin = "http://127.0.0.1:${server.address.port}"
        val requests = CopyOnWriteArrayList<String>()

        @Volatile
        var status = 200
        val validResponse = """{"deviceId":"123456789","sessionId":"browser-session","token":"route-session-token",
            "relayEndpoint":"$origin","agreedTransport":"WEBRTC"}"""

        @Volatile
        var response = validResponse
        val parsed = PairingImportParser.parse(
            BROWSER_INVITATION_TEST_LINK.substringBefore("&relay=") + "&relay=http%3A%2F%2F127.0.0.1%3A${server.address.port}",
        ).getOrThrow()
        val profile = ConnectionProfile(
            id = "browser-test",
            name = "Browser screen",
            hostId = parsed.hostId,
            relayUrl = origin,
            relayDeviceId = "123456789",
            directP2P = false,
            preferredTransportOverride = TransportPreference.WEBRTC,
            browserScreen = parsed.browserScreen,
        )
        val record = DeviceTrustRecord(
            hostId = profile.hostId,
            deviceId = "123456789",
            displayName = "Browser screen",
            permissions = setOf(DeviceTrustPermission.VIEW),
            createdAtEpochMs = 1,
            updatedAtEpochMs = 1,
        )
        val trust = BrowserTrust(record, BROWSER_INVITATION_TEST_KEY)
        val config = BrowserConfig()
        val registry = KtorRelayDeviceRegistry(config)
        val resolver = DefaultHostEndpointResolver(config, HostRegistry(), registry, TailscaleProbe(), WireGuardProbe())
        val useCase = ConnectToHostUseCase(config, NegotiateCapabilitiesUseCase(config), resolver, deviceTrustRepository = trust)

        init {
            server.createContext("/v1/devices/support-connect") { exchange ->
                requests += exchange.requestBody.bufferedReader().readText()
                val bytes = response.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
        }

        suspend fun connect() = useCase(
            profile,
            StreamQualityProfiles.hostCapability(),
            StreamQualityProfiles.clientCapability(config.getConfig().streaming),
        )
    }
}

private class BrowserConfig : ConfigRepository {
    private val value = MutableStateFlow(LuminaConfig())
    override fun observeConfig() = value
    override suspend fun getConfig() = value.value
    override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
        value.value = transform(value.value)
    }
    override suspend fun loadFromYaml(yaml: String) = value.value
    override suspend fun exportToYaml() = ""
}

private class BrowserTrust(var record: DeviceTrustRecord, var credential: String) : DeviceTrustRepository {
    override suspend fun list(hostId: String) = listOf(record).filter { it.hostId == hostId }
    override suspend fun get(hostId: String, deviceId: String) = record.takeIf { it.hostId == hostId && it.deviceId == deviceId }
    override suspend fun credentialForHost(hostId: String) =
        record.takeIf { it.hostId == hostId && it.status == DeviceTrustStatus.ACTIVE }?.let { credential }
    override suspend fun credentialForDevice(hostId: String, deviceId: String) = get(hostId, deviceId)?.let { credential }
    override suspend fun enroll(record: DeviceTrustRecord, credential: String): DeviceTrustRecord = error("read-only fixture")
    override suspend fun restore(record: DeviceTrustRecord?, credential: String?, hostId: String, deviceId: String): Unit =
        error("read-only fixture")
    override suspend fun revoke(hostId: String, deviceId: String): DeviceTrustRecord = error("read-only fixture")
    override suspend fun delete(hostId: String, deviceId: String): Unit = error("read-only fixture")
    override suspend fun rotate(hostId: String, deviceId: String, credential: String): DeviceTrustRecord = error("read-only fixture")
}
