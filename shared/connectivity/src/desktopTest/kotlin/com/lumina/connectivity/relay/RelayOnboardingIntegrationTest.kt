package com.lumina.connectivity.relay

import com.lumina.connectivity.DefaultConnectivityManager
import com.lumina.connectivity.NearbyDiscoveryException
import com.lumina.connectivity.discovery.DiscoveredHost
import com.lumina.connectivity.discovery.MdnsDiscovery
import com.lumina.connectivity.discovery.VncDiscovery
import com.lumina.connectivity.registry.HostRegistry
import com.lumina.connectivity.registry.HostRouteState
import com.lumina.connectivity.registry.PresenceSource
import com.lumina.connectivity.registry.RegisteredHost
import com.lumina.connectivity.resolver.DefaultHostEndpointResolver
import com.lumina.connectivity.tailscale.TailscaleProbe
import com.lumina.connectivity.usecase.ConnectToHostUseCase
import com.lumina.connectivity.wireguard.WireGuardProbe
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.DeviceTrustRecord
import com.lumina.domain.model.DeviceTrustStatus
import com.lumina.domain.model.DiscoverySighting
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.model.TransportPreference
import com.lumina.domain.model.TransportType
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.repository.DeviceTrustRepository
import com.lumina.domain.repository.HostRepository
import com.lumina.domain.usecase.NegotiateCapabilitiesUseCase
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Real loopback HTTP and production resolver/negotiator, without a remote video peer. */
class RelayOnboardingIntegrationTest {
    /** The scan under test is mDNS; VNC stays a failing backend, like a headless run without the FFI library. */
    private val vncDiscovery = VncDiscovery { error("VNC scan unavailable in tests") }

    @Test
    fun supportRoutingUsesIndependentLocalPairingWithoutASecondMint() = checkSupportRouting("""[{"urls":["stun:example.test:3478"]}]""")

    @Test
    fun explicitHostOnlyIceSurvivesResolutionWithStaleSavedServers() = checkSupportRouting("[]")

    private fun checkSupportRouting(advertisedIce: String) = runBlocking {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/devices/support-connect") { exchange ->
            requests.incrementAndGet()
            val request = exchange.requestBody.bufferedReader().readText()
            val valid = request.contains("123456")
            val response = if (valid) {
                """{"deviceId":"123456789","sessionId":"support-session","token":"test-session-token",
                "relayEndpoint":"ws://127.0.0.1:${exchange.localAddress.port}/signal","hostCertB64":"test-certificate",
                "sessionSecret":"test-support-secret","agreedTransport":"WEBRTC",
                "iceServers":$advertisedIce}"""
            } else {
                """{"error":"invalid code"}"""
            }
            val bytes = response.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (valid) 200 else 401, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/v1/devices/connect") { exchange ->
            requests.incrementAndGet()
            exchange.sendResponseHeaders(500, -1)
            exchange.close()
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            val config = TestConfig(
                LuminaConfig().let {
                    it.copy(
                        connectivity = it.connectivity.copy(relayUrl = url, stunUrls = listOf("stun:old.example")),
                        security = it.security.copy(pairingCertificates = mapOf("123456789" to "locally-pinned-certificate")),
                    )
                },
            )
            val registry = KtorRelayDeviceRegistry(config)
            val authorized = registry.connectWithSupportCode(url, "123456")
            assertNull(registry.takeSupportConnection("http://127.0.0.1:1", authorized.deviceId), "Authorization is relay-scoped")
            assertNull(registry.takeSupportConnection(url, "987654321"), "Authorization is device-scoped")
            val resolver = DefaultHostEndpointResolver(config, HostRegistry(), registry, TailscaleProbe(), WireGuardProbe())
            val connect = ConnectToHostUseCase(
                config,
                NegotiateCapabilitiesUseCase(config),
                resolver,
                deviceTrustRepository = LocallyPairedRelayTrust(),
            )
            val session = connect(
                ConnectionProfile(
                    id = "support",
                    name = "Support",
                    hostId = authorized.deviceId,
                    preferredTransportOverride = TransportPreference.MOQ,
                ),
                StreamQualityProfiles.hostCapability(),
                StreamQualityProfiles.clientCapability(config.getConfig().streaming),
            )
            assertEquals(authorized.sessionId, session.sessionId)
            assertEquals(authorized.token, session.relayToken)
            assertEquals("locally-owned-endpoint-credential", session.e2eeCredential)
            assertEquals("locally-pinned-certificate", session.hostCertB64)
            assertEquals(authorized.iceServers, session.iceServers)
            assertEquals(TransportType.WEBRTC, session.agreed.transport)
            assertEquals(1, requests.get(), "Resolving must use the minted support session, not ask for a device password")
            val reminted = registry.takeSupportConnection(url, authorized.deviceId)
            assertNotNull(reminted, "A within-window re-resolve re-mints the support session instead of demanding a password")
            assertEquals(authorized.sessionId, reminted.sessionId)
            assertEquals(2, requests.get(), "The re-mint re-runs the support-code connect exactly once")
            assertNull(config.getConfig().viewer.relayConnectPassword, "A support session must not invent or persist a device password")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun supportHandoffWithinTheTtlIsClaimableExactlyOnce() = runBlocking {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/devices/support-connect") { exchange ->
            // The support code is single-use at the relay: only the first connect succeeds.
            val valid = requests.incrementAndGet() == 1
            val bytes =
                if (valid) {
                    """{"deviceId":"123456789","sessionId":"ttl-session","token":"ttl-token",
                    "relayEndpoint":"ws://127.0.0.1/signal"}""".toByteArray()
                } else {
                    """{"error":"invalid code"}""".toByteArray()
                }
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (valid) 200 else 401, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            val registry = KtorRelayDeviceRegistry(TestConfig(LuminaConfig()), supportHandoffTtlSeconds = 300)
            val authorized = registry.connectWithSupportCode(url, "123456")
            val claimed = registry.takeSupportConnection(url, authorized.deviceId)
            assertNotNull(claimed, "A fresh handoff within the TTL is claimable")
            assertEquals(authorized.sessionId, claimed.sessionId)
            // The pending handoff is one-time, and the consumed code can no longer
            // re-mint one — nothing further can be claimed for the device.
            assertNull(registry.takeSupportConnection(url, authorized.deviceId))
            assertEquals(2, requests.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun expiredSupportHandoffIsNotClaimableAfterTheTtl() = runBlocking {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/devices/support-connect") { exchange ->
            val valid = requests.incrementAndGet() == 1
            val bytes =
                if (valid) {
                    """{"deviceId":"123456789","sessionId":"expired-session","token":"expired-token",
                    "relayEndpoint":"ws://127.0.0.1/signal"}""".toByteArray()
                } else {
                    """{"error":"invalid code"}""".toByteArray()
                }
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(if (valid) 200 else 401, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:${server.address.port}"
            // Smallest injectable TTL: the pending handoff ages out the moment it is stored.
            val registry = KtorRelayDeviceRegistry(TestConfig(LuminaConfig()), supportHandoffTtlSeconds = 0)
            val authorized = registry.connectWithSupportCode(url, "123456")
            assertNull(
                registry.takeSupportConnection(url, authorized.deviceId),
                "An expired handoff must not be claimable",
            )
            assertEquals(2, requests.get(), "Expiry falls back to exactly one re-mint attempt, which the relay refuses")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun devicePasswordReachesTheRealRelayRequestAndReturnedSession() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var requestBody = ""
        server.createContext("/v1/devices/connect") { exchange ->
            requestBody = exchange.requestBody.bufferedReader().readText()
            val bytes =
                """{"sessionId":"device-session","token":"test-device-token","relayEndpoint":"ws://127.0.0.1:${server.address.port}/signal"}"""
                    .toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val config = TestConfig(
                LuminaConfig().let {
                    it.copy(
                        connectivity = it.connectivity.copy(relayUrl = "http://127.0.0.1:${server.address.port}"),
                        viewer = it.viewer.copy(
                            relayConnectPassword = "test-password",
                            relayConnectDeviceId = "123456789",
                            relayConnectUrl = "http://127.0.0.1:${server.address.port}",
                        ),
                    )
                },
            )
            val resolver =
                DefaultHostEndpointResolver(config, HostRegistry(), KtorRelayDeviceRegistry(config), TailscaleProbe(), WireGuardProbe())
            val endpoint = resolver.resolve(
                "123456789",
                ConnectionProfile(id = "device", name = "Device", hostId = "123456789"),
            ).getOrThrow()
            assertTrue(requestBody.contains("123456789"))
            assertTrue(requestBody.contains("test-password"))
            assertEquals("device-session", endpoint.relaySessionId)
            assertEquals("test-device-token", endpoint.relayToken)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun explicitNearbySearchInvokesDiscoveryWhenAutomaticDiscoveryIsOff() = runBlocking {
        val config = TestConfig(
            LuminaConfig().let {
                it.copy(
                    security = it.security.copy(pairingCertificates = mapOf("nearby" to "pinned-der")),
                    connectivity = it.connectivity.copy(
                        mdnsDiscovery = false,
                        tailscaleEnabled = false,
                        relayUrl = null,
                        preconnectHosts = listOf("nearby@100.107.85.3:4434"),
                    ),
                )
            },
        )
        var scans = 0
        var backendUnavailable = false
        val discovery = object : MdnsDiscovery {
            override suspend fun discover(): List<DiscoveredHost> {
                scans++
                if (backendUnavailable) error("Native discovery unavailable")
                return listOf(
                    DiscoveredHost("nearby", "Nearby computer", "192.0.2.10", 4434, Platform.LINUX),
                    DiscoveredHost("nearby", "Nearby computer", "192.0.2.11", 4434, Platform.LINUX),
                )
            }
            override suspend fun advertise(hostId: String, name: String, port: Int) = Unit
            override suspend fun stopAdvertising() = Unit
        }
        val registry = KtorRelayDeviceRegistry(config)
        val hosts = object : HostRepository {
            private val flow = MutableStateFlow(emptyList<RemoteHost>())
            override fun observeHosts() = flow
            override suspend fun getHost(id: String) = flow.value.firstOrNull { it.id == id }
            override suspend fun upsertHost(host: RemoteHost) {
                flow.value = flow.value.filterNot { it.id == host.id } + host
            }
            override suspend fun removeHost(id: String) {
                flow.value = flow.value.filterNot { it.id == id }
            }
            override suspend fun discoverLocalHosts() = flow.value
            override suspend fun publishDiscovered(hosts: List<RemoteHost>) {
                flow.value = hosts
            }
        }
        val cache = HostRegistry()
        val connectivity =
            DefaultConnectivityManager(
                config,
                discovery,
                vncDiscovery,
                KtorRelayClient(config, registry),
                registry,
                cache,
                TailscaleProbe(),
                hosts,
            )
        connectivity.discoverHosts()
        assertEquals(0, scans)
        val found = connectivity.discoverHosts(forceLocalDiscovery = true)
        assertEquals(1, scans)
        assertTrue(found.any { it.id == "nearby" && it.address == "192.0.2.10" })
        assertEquals(1, found.count { it.id == "nearby" }, "Interfaces must not duplicate the computer")
        val resolver = DefaultHostEndpointResolver(config, cache, registry, TailscaleProbe(), WireGuardProbe())
        val endpoint = resolver.resolve("nearby", ConnectionProfile(id = "paired", name = "Paired", hostId = "nearby")).getOrThrow()
        assertEquals(listOf("192.0.2.10:4434", "192.0.2.11:4434", "100.107.85.3:4434"), endpoint.hostAddressCandidates)
        assertFalse(
            config.getConfig().connectivity.mdnsDiscovery,
            "One explicit search must not change the saved automatic-discovery preference",
        )
        backendUnavailable = true
        assertFailsWith<NearbyDiscoveryException> { connectivity.discoverHosts(forceLocalDiscovery = true) }
        val cached = resolver.resolve("nearby", ConnectionProfile(id = "paired", name = "Paired", hostId = "nearby")).getOrThrow()
        assertEquals(emptyList(), cached.hostAddressCandidates, "Failed native discovery clears ephemeral route hints")
        assertEquals("100.107.85.3:4434", cached.hostAddress, "A failed scan retains the paired fallback")
    }

    @Test
    fun localOnlySearchSkipsRelayAndPreservesUnscannedPresence() = runBlocking {
        val config = TestConfig(
            LuminaConfig().let {
                it.copy(
                    connectivity = it.connectivity.copy(
                        mdnsDiscovery = false,
                        tailscaleEnabled = true,
                        relayUrl = "https://relay.example.test",
                    ),
                )
            },
        )
        var scans = 0
        val discovery = object : MdnsDiscovery {
            override suspend fun discover(): List<DiscoveredHost> {
                scans++
                return listOf(DiscoveredHost("nearby", "Nearby computer", "192.0.2.10", 4433, Platform.LINUX))
            }
            override suspend fun advertise(hostId: String, name: String, port: Int) = Unit
            override suspend fun stopAdvertising() = Unit
        }
        var relayRequests = 0
        val registry = object : RelayDeviceRegistry by KtorRelayDeviceRegistry(config) {
            override suspend fun listDevices(relayUrl: String): List<RelayDeviceInfo> {
                relayRequests++
                error("Local search must not contact the relay")
            }
        }
        val cache = HostRegistry()
        cache.upsert(
            RegisteredHost(
                "relay-host",
                "Remote computer",
                "relay.example.test",
                4433,
                Platform.LINUX,
                ConnectivityPath.RELAY,
                routeState = HostRouteState.observed(PresenceSource.RELAY),
            ),
        )
        val hosts = object : HostRepository {
            private val flow = MutableStateFlow(emptyList<RemoteHost>())
            override fun observeHosts() = flow
            override suspend fun getHost(id: String) = flow.value.firstOrNull { it.id == id }
            override suspend fun upsertHost(host: RemoteHost) {
                flow.value = flow.value.filterNot { it.id == host.id } + host
            }
            override suspend fun removeHost(id: String) {
                flow.value = flow.value.filterNot { it.id == id }
            }
            override suspend fun discoverLocalHosts() = flow.value
            override suspend fun publishDiscovered(hosts: List<RemoteHost>) {
                flow.value = hosts
            }
        }
        val connectivity =
            DefaultConnectivityManager(
                config,
                discovery,
                vncDiscovery,
                KtorRelayClient(config, registry),
                registry,
                cache,
                TailscaleProbe(),
                hosts,
            )
        val found = connectivity.discoverHosts(localOnly = true)
        assertEquals(1, scans)
        assertEquals(0, relayRequests)
        assertEquals(DiscoverySighting.PRODUCT_RELAY, found.first { it.id == "relay-host" }.presence.discoverySighting)
        assertEquals(DiscoverySighting.MDNS, found.first { it.id == "nearby" }.presence.discoverySighting)
        assertTrue(found.any { it.id == "nearby" && it.address == "192.0.2.10" })
        assertFalse(
            config.getConfig().connectivity.mdnsDiscovery,
            "One explicit search must not change the saved automatic-discovery preference",
        )
    }

    @Test
    fun explicitNearbySearchReportsBackendFailureInsteadOfAnEmptySuccessfulScan() = runBlocking {
        val config = TestConfig(
            LuminaConfig().let {
                it.copy(connectivity = it.connectivity.copy(mdnsDiscovery = false, tailscaleEnabled = false, relayUrl = null))
            },
        )
        var scans = 0
        var backendUnavailable = true
        val discovery = object : MdnsDiscovery {
            override suspend fun discover(): List<DiscoveredHost> {
                scans++
                if (backendUnavailable) error("mDNS service unavailable")
                return emptyList()
            }
            override suspend fun advertise(hostId: String, name: String, port: Int) = Unit
            override suspend fun stopAdvertising() = Unit
        }
        val registry = KtorRelayDeviceRegistry(config)
        val hosts = object : HostRepository {
            private val flow = MutableStateFlow(emptyList<RemoteHost>())
            override fun observeHosts() = flow
            override suspend fun getHost(id: String) = flow.value.firstOrNull { it.id == id }
            override suspend fun upsertHost(host: RemoteHost) {
                flow.value = flow.value.filterNot { it.id == host.id } + host
            }
            override suspend fun removeHost(id: String) {
                flow.value = flow.value.filterNot { it.id == id }
            }
            override suspend fun discoverLocalHosts() = flow.value
            override suspend fun publishDiscovered(hosts: List<RemoteHost>) {
                flow.value = hosts
            }
        }
        val connectivity =
            DefaultConnectivityManager(
                config,
                discovery,
                vncDiscovery,
                KtorRelayClient(config, registry),
                registry,
                HostRegistry(),
                TailscaleProbe(),
                hosts,
            )
        connectivity.discoverHosts()
        assertEquals(0, scans)
        assertFailsWith<NearbyDiscoveryException> {
            connectivity.discoverHosts(forceLocalDiscovery = true)
        }
        assertEquals(1, scans)
        backendUnavailable = false
        assertTrue(
            connectivity.discoverHosts(forceLocalDiscovery = true).isEmpty(),
            "Successful zero-host scan must remain an empty result, not an error",
        )
        assertEquals(2, scans)
    }
}

private class TestConfig(initial: LuminaConfig) : ConfigRepository {
    private val flow = MutableStateFlow(initial)
    override fun observeConfig() = flow
    override suspend fun getConfig() = flow.value
    override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
        flow.value = transform(flow.value)
    }
    override suspend fun loadFromYaml(yaml: String) = flow.value
    override suspend fun exportToYaml() = ""
}

/** Independent local pairing fixture. HTTP response credentials have no authority here. */
private class LocallyPairedRelayTrust : DeviceTrustRepository {
    private val record =
        DeviceTrustRecord(
            hostId = "123456789",
            deviceId = "paired-laptop",
            displayName = "Laptop",
            createdAtEpochMs = 1,
            updatedAtEpochMs = 1,
        )
    override suspend fun list(hostId: String) = listOf(record).filter { it.hostId == hostId }
    override suspend fun get(hostId: String, deviceId: String) = record.takeIf { it.hostId == hostId && it.deviceId == deviceId }
    override suspend fun credentialForHost(hostId: String) =
        record.takeIf { it.hostId == hostId && it.status == DeviceTrustStatus.ACTIVE }?.let { "locally-owned-endpoint-credential" }
    override suspend fun credentialForDevice(hostId: String, deviceId: String) =
        get(hostId, deviceId)?.let { "locally-owned-endpoint-credential" }
    override suspend fun enroll(record: DeviceTrustRecord, credential: String): DeviceTrustRecord = error("read-only local fixture")
    override suspend fun restore(record: DeviceTrustRecord?, credential: String?, hostId: String, deviceId: String): Unit =
        error("read-only local fixture")
    override suspend fun revoke(hostId: String, deviceId: String): DeviceTrustRecord = error("read-only local fixture")
    override suspend fun delete(hostId: String, deviceId: String): Unit = error("read-only local fixture")
    override suspend fun rotate(hostId: String, deviceId: String, credential: String): DeviceTrustRecord = error("read-only local fixture")
}
