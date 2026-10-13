package com.lumina.connectivity.resolver

import com.lumina.connectivity.registry.HostRegistry
import com.lumina.connectivity.registry.HostRouteState
import com.lumina.connectivity.registry.PresenceSource
import com.lumina.connectivity.registry.RegisteredHost
import com.lumina.connectivity.relay.KtorRelayDeviceRegistry
import com.lumina.connectivity.tailscale.TailscaleProbe
import com.lumina.connectivity.usecase.ConnectToHostUseCase
import com.lumina.connectivity.wireguard.WireGuardProbe
import com.lumina.domain.model.AuthenticatedReachability
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.Platform
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.usecase.NegotiateCapabilitiesUseCase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Discovery routes approval; it does not supply a certificate or authorize a session. */
class UnpairedNearbyResolutionTest {
    private val currentId = "cert_current"
    private val profile = ConnectionProfile(id = "current", name = "Omarchy", hostId = currentId)

    private fun defaults(): LuminaConfig = LuminaConfig().let { base ->
        base.copy(
            connectivity = base.connectivity.copy(
                relayUrl = "http://127.0.0.1:8080",
                tailscaleEnabled = false,
                preconnectHosts = listOf("cert_previous@192.0.2.205:4434"),
            ),
            security = base.security.copy(pairingCertificates = mapOf("cert_previous" to "previous-certificate")),
        )
    }

    private fun nearby(id: String = currentId, name: String = "Omarchy", observed: Boolean = true) = RegisteredHost(
        id,
        name,
        "192.0.2.169",
        4435,
        Platform.LINUX,
        ConnectivityPath.MDNS,
        routeState = if (observed) HostRouteState.observed(PresenceSource.MDNS) else HostRouteState.cached(ConnectivityPath.MDNS),
    )

    private fun resolver(config: ConfigRepository, registry: HostRegistry, connector: EndpointCandidateConnector) =
        DefaultHostEndpointResolver(config, registry, KtorRelayDeviceRegistry(config), TailscaleProbe(), WireGuardProbe(), connector)

    @Test fun liveUnpairedNativeAdvertisementReachesPairingWithoutTcpProbeOrOldCertificate() = runBlocking {
        val config = UnpairedConfig(defaults())
        val registry = HostRegistry().apply { upsert(nearby()) }
        val resolver =
            resolver(config, registry, EndpointCandidateConnector { _, _ -> error("TCP must not block the owner approval step") })
        val session = ConnectToHostUseCase(config, NegotiateCapabilitiesUseCase(config), resolver)(
            profile,
            StreamQualityProfiles.hostCapability(),
            StreamQualityProfiles.clientCapability(config.getConfig().streaming),
        )
        assertEquals("192.0.2.169:4435", session.hostAddress)
        assertEquals(ConnectivityPath.MDNS, session.connectionPath)
        assertNull(session.relayEndpoint)
        assertNull(session.hostCertB64, "A different saved identity cannot supply this computer's pin")
        assertNull(session.certPath, "The bundled development certificate is not remote identity")
        assertNull(session.e2eeCredential)
        assertTrue(session.agreed.e2ee, "Approval cannot downgrade encryption")
        assertEquals(AuthenticatedReachability.UNKNOWN, session.hostPresence.authenticatedReachability)
        assertEquals(mapOf("cert_previous" to "previous-certificate"), config.getConfig().security.pairingCertificates)
    }

    @Test fun cachedOrNameMatchedAdvertisementDoesNotBypassCandidatePolicy() = runBlocking {
        for (host in listOf(nearby(observed = false), nearby(id = "cert_other", name = currentId))) {
            val config = UnpairedConfig(defaults())
            val registry = HostRegistry().apply { upsert(host) }
            val attempts = mutableListOf<String>()
            val endpoint = resolver(
                config,
                registry,
                EndpointCandidateConnector { candidate, _ ->
                    attempts += candidate.hostAddress
                    EndpointAttemptResult.Failed(EndpointAttemptFailure(EndpointAttemptFailureKind.CONNECTION_TIMEOUT))
                },
            ).resolve(currentId, profile).getOrThrow()
            assertTrue(attempts.isNotEmpty(), "Only a current advertisement of the exact computer can hand off to approval")
            assertEquals(ConnectivityPath.RELAY, endpoint.path)
            assertNull(endpoint.hostCertB64)
        }
    }

    @Test fun pairedAdvertisementRetainsIdentityMismatchAsATerminalFailure() = runBlocking {
        val base = defaults()
        val config = UnpairedConfig(base.copy(security = base.security.copy(pairingCertificates = mapOf(currentId to "current-pin"))))
        val registry = HostRegistry().apply { upsert(nearby()) }
        val attempted = mutableListOf<PinnedEndpointIdentity?>()
        val result = resolver(
            config,
            registry,
            EndpointCandidateConnector { _, identity ->
                attempted += identity
                EndpointAttemptResult.Failed(EndpointAttemptFailure(EndpointAttemptFailureKind.IDENTITY_MISMATCH))
            },
        ).resolve(currentId, profile)
        assertTrue(result.isFailure)
        assertEquals(listOf<PinnedEndpointIdentity?>(PinnedEndpointIdentity(currentId, "current-pin")), attempted)
        assertEquals("Endpoint identity verification failed for $currentId", result.exceptionOrNull()?.message)
    }

    @Test fun disabledDirectPolicyStillBlocksTheApprovalEndpoint() = runBlocking {
        val base = defaults()
        val config = UnpairedConfig(base.copy(connectivity = base.connectivity.copy(directP2P = false, relayFallback = false)))
        val registry = HostRegistry().apply { upsert(nearby()) }
        val result = resolver(config, registry, EndpointCandidateConnector { _, _ -> error("Disabled direct routing cannot probe") })
            .resolve(currentId, profile)
        assertEquals(RouteResolutionFailure.DIRECT_ROUTE_DISABLED, assertIs<RouteResolutionException>(result.exceptionOrNull()).failure)
    }
}

private class UnpairedConfig(initial: LuminaConfig) : ConfigRepository {
    private val config = MutableStateFlow(initial)
    override fun observeConfig(): Flow<LuminaConfig> = config
    override suspend fun getConfig() = config.value
    override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
        config.value = transform(config.value)
    }
    override suspend fun loadFromYaml(yaml: String) = config.value
    override suspend fun exportToYaml() = ""
}
