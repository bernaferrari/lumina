package com.lumina.connectivity

import com.lumina.connectivity.discovery.RustMdnsDiscovery
import com.lumina.connectivity.discovery.VncDiscovery
import com.lumina.connectivity.registry.HostRegistry
import com.lumina.connectivity.relay.KtorRelayClient
import com.lumina.connectivity.relay.KtorRelayDeviceRegistry
import com.lumina.connectivity.resolver.DefaultHostEndpointResolver
import com.lumina.connectivity.tailscale.TailscaleProbe
import com.lumina.connectivity.wireguard.WireGuardProbe
import com.lumina.domain.model.Capability
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.SessionRole
import com.lumina.domain.model.VideoCodec
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.repository.HostRepository
import com.lumina.engine.protocol.LuminaProtocolEngine
import com.lumina.engine.rust.NativeLibraryLoader
import com.lumina.engine.rust.RustEngineBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Actual discovery -> paired resolver -> authenticated QUIC. No synthetic discovery entries. */
class NativeNearbyAcceptanceTest {
    @Test fun discoveredInterfaceConnectsWithThePinnedIdentityAndUnavailableSavedEndpoint() = runBlocking {
        val directory = System.getenv("LUMINA_ACCEPTANCE_IDENTITY_DIR")
        val expected = System.getenv("LUMINA_ACCEPTANCE_HOST")
        assumeTrue("Requires an explicitly configured nearby native host", directory != null && expected != null)
        val identity = Path.of(requireNotNull(directory))
        val certificate = Files.readAllBytes(identity.resolve("cert.der"))
        val hostId = "cert_" + MessageDigest.getInstance("SHA-256").digest(certificate).joinToString("") { "%02x".format(it) }
        val config = NearbyAcceptanceConfig(
            LuminaConfig().let {
                it.copy(
                    security = it.security.copy(pairingCertificates = mapOf(hostId to Base64.getEncoder().encodeToString(certificate))),
                    connectivity = it.connectivity.copy(
                        mdnsDiscovery = false,
                        tailscaleEnabled = false,
                        preferTailscaleOverLan = false,
                        relayUrl = null,
                        preconnectHosts = listOf("$hostId@127.0.0.1:1"),
                    ),
                )
            },
        )
        NativeLibraryLoader.ensureLoaded()
        val registry = HostRegistry()
        val relay = KtorRelayDeviceRegistry(config)
        val hosts = NearbyAcceptanceHosts()
        val manager = DefaultConnectivityManager(
            config,
            RustMdnsDiscovery(),
            VncDiscovery { emptyList() },
            KtorRelayClient(config, relay),
            relay,
            registry,
            TailscaleProbe(),
            hosts,
        )
        val discovered = manager.discoverHosts(forceLocalDiscovery = true, localOnly = true)
        assertEquals(
            1,
            discovered.count {
                it.id == hostId
            },
            "The paired computer must appear once; discovered=${discovered.map { it.id to it.address }} expected=$hostId",
        )
        val resolver = DefaultHostEndpointResolver(config, registry, relay, TailscaleProbe(), WireGuardProbe())
        val endpoint = resolver.resolve(hostId, ConnectionProfile(id = "nearby-proof", name = "Nearby proof", hostId = hostId)).getOrThrow()
        assertTrue(
            expected in endpoint.hostAddressCandidates,
            "Discovery must retain the working interface; got ${endpoint.hostAddressCandidates}",
        )
        val engine = LuminaProtocolEngine(RustEngineBridge())
        try {
            val capability = Capability(videoCodec = VideoCodec.H264)
            val started = System.nanoTime()
            engine.connectDesktopCompanion(
                NegotiatedSession(
                    sessionId = "nearby-proof", role = SessionRole.VIEWER,
                    hostCapabilities = capability, clientCapabilities = capability, agreed = capability,
                    hostAddress = endpoint.hostAddress, hostAddressCandidates = endpoint.hostAddressCandidates,
                    hostCertB64 = endpoint.hostCertB64,
                    e2eeCredential = Files.readString(identity.resolve("credential")).trim(),
                ),
            ).getOrThrow()
            assertEquals(expected, engine.connectedEndpoint, "Diagnostics must identify the authenticated winning route")
            assertTrue(engine.fetchDesktopCompanion().getOrThrow().supported)
            val elapsed = (System.nanoTime() - started) / 1_000_000
            assertTrue(elapsed < 2500, "An unavailable saved endpoint must not delay the nearby connection: ${elapsed}ms")
            println("native_nearby interfaces=${endpoint.hostAddressCandidates.size - 1} authenticated_snapshot=true connected_ms=$elapsed")
        } finally {
            engine.disconnect().getOrThrow()
            assertEquals(null, engine.connectedEndpoint)
        }
    }
}

private class NearbyAcceptanceConfig(initial: LuminaConfig) : ConfigRepository {
    private val state = MutableStateFlow(initial)
    override fun observeConfig() = state
    override suspend fun getConfig() = state.value
    override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
        state.value = transform(state.value)
    }
    override suspend fun loadFromYaml(yaml: String) = state.value
    override suspend fun exportToYaml() = ""
}

private class NearbyAcceptanceHosts : HostRepository {
    private val state = MutableStateFlow(emptyList<RemoteHost>())
    override fun observeHosts() = state
    override suspend fun getHost(id: String) = state.value.firstOrNull { it.id == id }
    override suspend fun upsertHost(host: RemoteHost) {
        state.value = state.value.filterNot { it.id == host.id } + host
    }
    override suspend fun removeHost(id: String) {
        state.value = state.value.filterNot { it.id == id }
    }
    override suspend fun discoverLocalHosts() = state.value
    override suspend fun publishDiscovered(hosts: List<RemoteHost>) {
        state.value = hosts
    }
}
