package com.lumina.ui.viewmodel.home

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.lumina.connectivity.ConnectionState
import com.lumina.connectivity.ConnectivityManager
import com.lumina.connectivity.P2PSession
import com.lumina.connectivity.RelaySession
import com.lumina.connectivity.pairing.PairingCredentialRepository
import com.lumina.connectivity.pairing.PairingImportCoordinator
import com.lumina.connectivity.rdp.RdpMachineStore
import com.lumina.connectivity.relay.RelayBootstrapClient
import com.lumina.connectivity.relay.RelayConnectivityException
import com.lumina.connectivity.relay.RelayDeviceConnection
import com.lumina.connectivity.relay.RelayDeviceInfo
import com.lumina.connectivity.relay.RelayDeviceRegistration
import com.lumina.connectivity.relay.RelayDeviceRegistry
import com.lumina.connectivity.relay.RelayPendingSession
import com.lumina.connectivity.relay.RelaySupportCode
import com.lumina.connectivity.relay.RelaySupportConnection
import com.lumina.connectivity.vnc.VncMachineStore
import com.lumina.domain.db.LuminaDatabase
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.DeviceTrustPermission
import com.lumina.domain.model.DeviceTrustRecord
import com.lumina.domain.model.DiscoverySighting
import com.lumina.domain.model.HostPresence
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.SavedHost
import com.lumina.domain.model.SessionInvitation
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.TransportPreference
import com.lumina.domain.model.TransportType
import com.lumina.domain.repository.DeviceTrustRepository
import com.lumina.domain.repository.MachineLifecycleRepository
import com.lumina.domain.repository.SessionRepository
import com.lumina.domain.repository.SqlDelightHostRepository
import com.lumina.domain.repository.SqlDelightSavedHostRepository
import com.lumina.domain.security.CredentialVault
import com.lumina.domain.usecase.GenerateInvitationUseCase
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.eventlog.InteractionLogger
import com.lumina.eventlog.JsonlEventLogWriter
import com.lumina.plugins.DefaultPluginEventBus
import com.lumina.ui.relay.RelayDevicePresence
import com.lumina.ui.relay.RelayHostSessionWatcher
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_couldn_t_reach_the_connection_server_2
import com.lumina.ui.res.msg_enter_an_ip_address_or_hostname
import com.lumina.ui.res.msg_enter_the_6_digit_support_code
import com.lumina.ui.text.assertText
import com.lumina.ui.text.describe
import com.lumina.ui.viewmodel.HomeSideEffect
import com.lumina.ui.viewmodel.HomeViewModel
import com.lumina.ui.viewmodel.session.FakeConfigRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Drives the production HomeViewModel and pairing importer through the same
 * navigation effects consumed by LuminaNavHost. No network/session engine is
 * opened. Real in-memory address-book repositories preserve saved-entry data.
 */
class HomeNativeSessionRoutingTest {
    private val nativeHost = RemoteHost("cert_native_route_fixture", "Omarchy", Platform.LINUX)

    @Test
    fun failedSupportCodeRetainsInlineRecoveryAndOnlyAnAcceptedRetryRequestsNavigation() = runBlocking {
        val registry = SupportCodeRequests()
        val harness = harness(registry = registry, relayUrl = "https://relay.example.test")
        try {
            val originalHost = harness.config.getConfig().viewer.lastConnectedHostId
            val first = harness.vm.connectToRelayWithSupportCode(" 123456 ")
            assertEquals("123456", withTimeout(5_000) { registry.requests.receive() })
            assertTrue(harness.vm.container.stateFlow.value.supportCodeBusy)
            assertEquals(null, harness.vm.container.stateFlow.value.supportCodeError)
            harness.vm.connectToRelayWithSupportCode("123456").join()
            assertTrue(registry.requests.tryReceive().isFailure, "A rapid Enter/click pair cannot consume the one-time code twice")
            registry.outcomes.send(Result.failure(RelayConnectivityException("raw private token=should-not-be-shown")))
            first.join()
            val failed = harness.vm.container.stateFlow.value
            assertFalse(failed.supportCodeBusy)
            assertText(Res.string.msg_couldn_t_reach_the_connection_server_2, failed.supportCodeError)
            assertEquals(0L, failed.supportCodeLaunchRevision)
            assertEquals(originalHost, harness.config.getConfig().viewer.lastConnectedHostId)
            assertTrue(harness.hasNoRoute())

            val retry = harness.vm.connectToRelayWithSupportCode("654321")
            assertEquals("654321", withTimeout(5_000) { registry.requests.receive() })
            assertTrue(harness.vm.container.stateFlow.value.supportCodeBusy)
            assertEquals(null, harness.vm.container.stateFlow.value.supportCodeError)
            registry.outcomes.send(Result.success(supportConnection()))
            retry.join()
            assertEquals(HomeSideEffect.NavigateToSession("123456789"), harness.awaitRoute())
            assertEquals(1L, harness.vm.container.stateFlow.value.supportCodeLaunchRevision)
            assertFalse(harness.vm.container.stateFlow.value.supportCodeBusy)
            assertEquals(
                originalHost,
                harness.config.getConfig().viewer.lastConnectedHostId,
                "An accepted code is not yet an authenticated session",
            )
            assertTrue(harness.hasNoRoute(), "An accepted code requests exactly one session launch")
        } finally {
            harness.close()
            registry.requests.close()
            registry.outcomes.close()
        }
    }

    @Test
    fun invalidSupportCodeStaysInlineAndNeverTouchesTheServerOrNavigation() = runBlocking {
        val registry = SupportCodeRequests()
        val harness = harness(registry = registry, relayUrl = "https://relay.example.test")
        try {
            harness.vm.connectToRelayWithSupportCode("12").join()
            assertText(Res.string.msg_enter_the_6_digit_support_code, harness.vm.container.stateFlow.value.supportCodeError)
            assertFalse(harness.vm.container.stateFlow.value.supportCodeBusy)
            assertTrue(registry.requests.tryReceive().isFailure)
            assertTrue(harness.hasNoRoute())
        } finally {
            harness.close()
            registry.requests.close()
            registry.outcomes.close()
        }
    }

    @Test
    fun cancelledSupportCodeDoesNotBecomeAnErrorAndReleasesAdmissionForTheNextAttempt() = runBlocking {
        val registry = SupportCodeRequests()
        val harness = harness(registry = registry, relayUrl = "https://relay.example.test")
        try {
            val first = harness.vm.connectToRelayWithSupportCode("123456")
            assertEquals("123456", withTimeout(5_000) { registry.requests.receive() })
            first.cancel()
            first.join()
            assertFalse(harness.vm.container.stateFlow.value.supportCodeBusy)
            assertEquals(null, harness.vm.container.stateFlow.value.supportCodeError)
            assertTrue(harness.hasNoRoute())
            val retry = harness.vm.connectToRelayWithSupportCode("654321")
            assertEquals("654321", withTimeout(5_000) { registry.requests.receive() })
            registry.outcomes.send(Result.success(supportConnection()))
            retry.join()
            assertEquals(HomeSideEffect.NavigateToSession("123456789"), harness.awaitRoute())
        } finally {
            harness.close()
            registry.requests.close()
            registry.outcomes.close()
        }
    }

    private fun supportConnection() = RelaySupportConnection("123456789", "fixture-session", "fixture-token", "wss://relay.example.test")

    @Test
    fun clickingAnOlderPairingReviewCannotConfirmTheNewerRequest() = runBlocking {
        val harness = harness()
        try {
            harness.vm.previewPairing(nativeInvitation()).join()
            val older = requireNotNull(harness.vm.container.stateFlow.value.pairingRequestId)
            harness.vm.previewPairing(BROWSER_INVITATION, saveOnly = true).join()
            val newer = requireNotNull(harness.vm.container.stateFlow.value.pairingRequestId)

            harness.vm.confirmPairing(older).join()
            harness.vm.dismissPairing(older).join()

            assertTrue(harness.sessions.getProfiles().isEmpty())
            assertEquals(newer, harness.vm.container.stateFlow.value.pairingRequestId)
            assertTrue(harness.vm.container.stateFlow.value.pairingSaveOnly)
        } finally {
            harness.close()
        }
    }

    @Test
    fun confirmedNativeInvitationOpensNativeVideoWithoutChangingItsViewGrant() = runBlocking {
        val harness = harness()
        try {
            harness.vm.previewPairing(nativeInvitation()).join()
            assertNotNull(harness.vm.container.stateFlow.value.pairingPreview)
            harness.vm.confirmPairing(requireNotNull(harness.vm.container.stateFlow.value.pairingRequestId)).join()
            val route = harness.awaitRoute()
            assertTrue(route.hostId.startsWith("cert_"))
            assertEquals(setOf(DeviceTrustPermission.VIEW), harness.trust.list(route.hostId).single().permissions)
            assertTrue(harness.config.getConfig().security.pairingCertificates.containsKey(route.hostId))
            assertEquals(TransportType.QUIC, harness.sessions.getProfiles().single().preferredTransport)
            assertFalse(route.companionMode, "Add and open must use the native screen engine")
        } finally {
            harness.close()
        }
    }

    @Test
    fun addressBookConnectKeepsItsNameAndNotesAndOpensNativeVideo() = runBlocking {
        val entry = SavedHost("office-entry", nativeHost.id, "Office Linux", Platform.LINUX, notes = "keep these notes")
        val harness = harness(saved = entry)
        try {
            withTimeout(5_000) {
                harness.vm.container.stateFlow.filter { state -> state.addressBook.any { it.id == entry.id } }.first()
            }
            harness.vm.connectToSavedHost(entry).join()
            val route = harness.awaitRoute()
            val saved = harness.saved.getByHostId(nativeHost.id)
            assertEquals("Office Linux", saved?.displayName)
            assertEquals(entry.notes, saved?.notes)
            assertEquals(HomeSideEffect.NavigateToSession(nativeHost.id), route)
        } finally {
            harness.close()
        }
    }

    @Test
    fun discoveredCertificateHostUsesTheNativeDefault() = runBlocking {
        val harness = harness()
        try {
            harness.hosts.publishDiscovered(
                listOf(nativeHost.copy(presence = HostPresence(discoverySighting = DiscoverySighting.MDNS))),
            )
            withTimeout(5_000) {
                harness.vm.container.stateFlow.filter { state -> state.hosts.any { it.id == nativeHost.id } }.first()
            }
            harness.vm.connectToHost(nativeHost.id).join()
            assertEquals(HomeSideEffect.NavigateToSession(nativeHost.id), harness.awaitRoute())
        } finally {
            harness.close()
        }
    }

    @Test
    fun automaticReconnectUsesTheNativeDefaultForTheSavedCertificateHost() = runBlocking {
        val harness = harness(autoConnect = true)
        try {
            assertEquals(HomeSideEffect.NavigateToSession(nativeHost.id), harness.awaitRoute())
        } finally {
            harness.close()
        }
    }

    @Test
    fun primaryHomeConnectRemainsExplicitlyNative() = runBlocking {
        val harness = harness()
        try {
            harness.vm.connectToHost(nativeHost.id, companionMode = false).join()
            assertEquals(HomeSideEffect.NavigateToSession(nativeHost.id), harness.awaitRoute())
        } finally {
            harness.close()
        }
    }

    @Test
    fun explicitCompanionActionStillSelectsCompanionMode() = runBlocking {
        val harness = harness()
        try {
            harness.vm.connectToHost(nativeHost.id, companionMode = true).join()
            assertEquals(HomeSideEffect.NavigateToSession(nativeHost.id, companionMode = true), harness.awaitRoute())
        } finally {
            harness.close()
        }
    }

    @Test
    fun browserInvitationKeepsItsBrowserProfileAndViewOnlyGrant() = runBlocking {
        val harness = harness()
        try {
            harness.vm.previewPairing(BROWSER_INVITATION).join()
            harness.vm.confirmPairing(requireNotNull(harness.vm.container.stateFlow.value.pairingRequestId)).join()
            val route = harness.awaitRoute()
            val profile = harness.sessions.getProfiles().single { it.hostId == route.hostId }
            assertFalse(route.companionMode)
            assertNotNull(profile.browserScreen)
            assertEquals(TransportPreference.WEBRTC, profile.preferredTransportOverride)
            assertEquals(setOf(DeviceTrustPermission.VIEW), harness.trust.list(route.hostId).single().permissions)
            assertTrue(harness.config.getConfig().security.pairingCertificates.isEmpty())
        } finally {
            harness.close()
        }
    }

    @Test
    fun ordinaryHostIdentifiersKeepTheirExistingSessionDefault() = runBlocking {
        val harness = harness()
        try {
            for (id in listOf("lan-host", "vnc://fixture.invalid:5900", "rdp://fixture.invalid:3389")) {
                harness.vm.connectToHost(id).join()
                assertEquals(HomeSideEffect.NavigateToSession(id), harness.awaitRoute())
            }
        } finally {
            harness.close()
        }
    }

    @Test
    fun invalidTypedAddressIsRejectedWithoutConfigurationOrNavigation() = runBlocking {
        val harness = harness()
        try {
            val before = harness.config.getConfig()
            harness.vm.connectToAddress("<redacted>").join()
            assertEquals(before, harness.config.getConfig(), "Rejected input cannot become the last saved computer")
            assertFalse(harness.vm.container.stateFlow.value.connectionStatus == com.lumina.domain.model.ConnectionStatus.CONNECTING)
            assertText(Res.string.msg_enter_an_ip_address_or_hostname, harness.awaitMessage().message)
            assertTrue(harness.hasNoRoute())
        } finally {
            harness.close()
        }
    }

    @Test
    fun directManualSubmissionCannotPersistAnInvitationKeyOrNavigate() = runBlocking {
        val harness = harness()
        try {
            val before = harness.config.getConfig()
            harness.vm.connectToAddress("http://127.0.0.1:63616/#code=123456&device=123456789&key=fixture-private-key").join()
            assertEquals(before, harness.config.getConfig())
            val message = harness.awaitMessage().message
            assertFalse("fixture-private-key" in message.describe())
            assertTrue(harness.hasNoRoute())
        } finally {
            harness.close()
        }
    }

    private class Harness(
        val vm: HomeViewModel,
        val config: FakeConfigRepository,
        val hosts: SqlDelightHostRepository,
        val saved: SqlDelightSavedHostRepository,
        val sessions: RoutingSessions,
        val trust: RoutingTrust,
        private val scope: CoroutineScope,
        private val lifecycle: kotlinx.coroutines.Job,
        private val driver: JdbcSqliteDriver,
        private val effects: Channel<HomeSideEffect.NavigateToSession>,
        private val messages: Channel<HomeSideEffect.ShowMessage>,
    ) {
        suspend fun awaitRoute(): HomeSideEffect.NavigateToSession = withTimeout(5_000) { effects.receive() }
        suspend fun awaitMessage(): HomeSideEffect.ShowMessage = withTimeout(5_000) { messages.receive() }
        fun hasNoRoute(): Boolean = effects.tryReceive().isFailure

        suspend fun close() {
            vm.close()
            scope.cancel()
            lifecycle.join()
            effects.close()
            messages.close()
            driver.close()
        }
    }

    /** Reuses the isolated Home dependencies while letting the real NavHost own navigation effects. */
    internal suspend fun navigationFixture(): Pair<HomeViewModel, suspend () -> Unit> {
        val fixture = harness(collectEffects = false)
        return fixture.vm to { fixture.close() }
    }

    /** [navigationFixture] with [computers] already known, for renders of a Home that has some. */
    internal suspend fun navigationFixture(computers: List<RemoteHost>): Pair<HomeViewModel, suspend () -> Unit> {
        val fixture = harness(collectEffects = false)
        computers.forEach { fixture.hosts.upsertHost(it) }
        return fixture.vm to { fixture.close() }
    }

    private suspend fun harness(
        autoConnect: Boolean = false,
        saved: SavedHost? = null,
        collectEffects: Boolean = true,
        registry: RelayDeviceRegistry = NoRoutingNetwork,
        relayUrl: String? = null,
    ): Harness {
        val initial = LuminaConfig().let { config ->
            config.copy(
                app = config.app.copy(autoConnectEnabled = autoConnect),
                connectivity = config.connectivity.copy(mdnsDiscovery = false, relayUrl = relayUrl),
                viewer = config.viewer.copy(lastConnectedHostId = nativeHost.id, lastConnectedHostName = nativeHost.displayName),
                features = config.features.copy(developerMode = false),
                security = config.security.copy(auditLogging = false),
            )
        }
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        LuminaDatabase.Schema.create(driver)
        val database = LuminaDatabase(driver)
        val hosts = SqlDelightHostRepository(database)
        val book = SqlDelightSavedHostRepository(database)
        saved?.let { book.upsert(it) }
        val config = FakeConfigRepository(initial)
        val sessions = RoutingSessions()
        val trust = RoutingTrust()
        val credentials = object : PairingCredentialRepository {
            private val entries = ConcurrentHashMap<String, String>()
            override suspend fun read(hostId: String): String? = entries[hostId]
            override suspend fun write(hostId: String, displayName: String, credential: String) {
                entries[hostId] = credential
            }
            override suspend fun delete(hostId: String) {
                entries.remove(hostId)
            }
        }
        val lifecycle = SupervisorJob()
        val scope = CoroutineScope(Dispatchers.Default + lifecycle)
        val bootstrap = RelayBootstrapClient(config)
        val vnc = VncMachineStore(sessions, sessions)
        val rdp = RdpMachineStore(sessions, sessions)
        val vault = CredentialVault(database)
        val presence = RelayDevicePresence(
            NoRoutingNetwork,
            config,
            RelayHostSessionWatcher(NoRoutingNetwork, config, RustEngineBridge()),
            scope,
        )
        val connect = HomeConnectCoordinator(config, hosts, sessions, sessions, book, vault, registry, bootstrap, vnc, rdp)
        val vm = HomeViewModel(
            discovery = HomeDiscoveryDeps(
                connectivity = NoRoutingConnectivity,
                hostRepository = hosts,
                savedHostRepository = book,
                sessionRepository = sessions,
                rdpMachineStore = rdp,
            ),
            relay = HomeRelayDeps(
                relayDeviceRegistry = registry,
                relayBootstrapClient = bootstrap,
                relayPresence = presence,
                generateInvitation = GenerateInvitationUseCase(),
                pairingImport = PairingImportCoordinator(config, hosts, sessions, credentials, trust),
            ),
            settings = HomeSettingsDeps(
                configRepository = config,
                homeSettings = HomeSettingsCoordinator(config),
                interactionLogger = InteractionLogger(
                    JsonlEventLogWriter("unused-home-route-fixture.jsonl"),
                    config,
                    DefaultPluginEventBus(),
                    scope,
                ),
            ),
            homeConnect = connect,
            parentScope = scope,
        )
        val effects = Channel<HomeSideEffect.NavigateToSession>(Channel.UNLIMITED)
        val messages = Channel<HomeSideEffect.ShowMessage>(Channel.UNLIMITED)
        if (collectEffects) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                vm.container.sideEffectFlow.collect { effect ->
                    when (effect) {
                        is HomeSideEffect.NavigateToSession -> effects.send(effect)
                        is HomeSideEffect.ShowMessage -> messages.send(effect)
                        else -> Unit
                    }
                }
            }
        }
        val result = Harness(vm, config, hosts, book, sessions, trust, scope, lifecycle, driver, effects, messages)
        try {
            withTimeout(5_000) { vm.container.stateFlow.filter { it.configHydrated }.first() }
            return result
        } catch (error: Throwable) {
            result.close()
            throw error
        }
    }

    private fun nativeInvitation(): String {
        val json = buildJsonObject {
            put("version", 1)
            put("name", "Native routing fixture")
            put("address", "fixture.invalid:4433")
            put("certificate", NATIVE_CERTIFICATE)
            put("credential", "public-native-route-fixture")
            put("deviceId", "native-route-device")
            put("permissions", JsonArray(listOf(JsonPrimitive("view"))))
        }
        return "lumina://host?data=${Base64.getUrlEncoder().encodeToString(json.toString().toByteArray())}"
    }
}

/** Only this explicit one-time-code request seam is allowed; every other registry call fails closed. */
private class SupportCodeRequests : RelayDeviceRegistry by NoRoutingNetwork {
    val requests = Channel<String>(Channel.UNLIMITED)
    val outcomes = Channel<Result<RelaySupportConnection>>(Channel.UNLIMITED)
    override suspend fun connectWithSupportCode(relayUrl: String, code: String): RelaySupportConnection {
        requests.send(code)
        return outcomes.receive().getOrThrow()
    }
}

private class RoutingSessions :
    SessionRepository,
    MachineLifecycleRepository {
    private val profiles = ConcurrentHashMap<String, ConnectionProfile>()
    override fun observeActiveSession(): Flow<NegotiatedSession?> = MutableStateFlow(null)
    override fun observeMetrics(): Flow<StreamMetrics> = MutableStateFlow(StreamMetrics())
    override suspend fun getProfiles(): List<ConnectionProfile> = profiles.values.toList()
    override suspend fun saveProfile(profile: ConnectionProfile) {
        profiles[profile.id] = profile
    }
    override suspend fun deleteProfile(id: String) {
        profiles.remove(id)
    }
    override suspend fun saveMachineAtomic(
        profile: ConnectionProfile,
        host: RemoteHost?,
        vncPassword: String?,
        sshPassword: String?,
        rdpPassword: String?,
    ) = saveProfile(profile)
    override suspend fun deleteMachineCascade(hostId: String) {
        profiles.entries.removeIf { it.value.hostId == hostId || it.key == hostId }
    }
    override suspend fun profileForHostId(hostId: String): ConnectionProfile? = profiles.values.firstOrNull {
        it.hostId == hostId || it.id == hostId
    }
}

private class RoutingTrust : DeviceTrustRepository {
    private val entries = ConcurrentHashMap<Pair<String, String>, Pair<DeviceTrustRecord, String>>()
    override suspend fun list(hostId: String): List<DeviceTrustRecord> = entries.values.map { it.first }.filter { it.hostId == hostId }
    override suspend fun get(hostId: String, deviceId: String): DeviceTrustRecord? = entries[hostId to deviceId]?.first
    override suspend fun enroll(record: DeviceTrustRecord, credential: String): DeviceTrustRecord {
        entries[record.hostId to record.deviceId] = record to credential
        return record
    }
    override suspend fun restore(record: DeviceTrustRecord?, credential: String?, hostId: String, deviceId: String) {
        entries.remove(hostId to deviceId)
        if (record != null) entries[hostId to deviceId] = record to requireNotNull(credential)
    }
    override suspend fun revoke(hostId: String, deviceId: String): DeviceTrustRecord = error("unexpected trust mutation")
    override suspend fun delete(hostId: String, deviceId: String) {
        entries.remove(hostId to deviceId)
    }
    override suspend fun rotate(hostId: String, deviceId: String, credential: String): DeviceTrustRecord =
        error("unexpected trust mutation")
    override suspend fun credentialForHost(hostId: String): String? = entries.values.singleOrNull { it.first.hostId == hostId }?.second
    override suspend fun credentialForDevice(hostId: String, deviceId: String): String? = entries[hostId to deviceId]?.second
}

private object NoRoutingConnectivity : ConnectivityManager {
    override fun observeConnectionState(): Flow<ConnectionState> = MutableStateFlow(ConnectionState())
    override suspend fun discoverHosts(forceLocalDiscovery: Boolean, localOnly: Boolean): List<RemoteHost> = emptyList()
    override suspend fun connectP2P(hostId: String): P2PSession = error("unexpected network connection")
    override suspend fun connectViaRelay(hostId: String, relayUrl: String): RelaySession = error("unexpected network connection")
    override suspend fun enableTailscale(): Result<Unit> = error("unexpected network connection")
    override suspend fun enableWireGuard(config: String): Result<Unit> = error("unexpected network connection")
}

private object NoRoutingNetwork : RelayDeviceRegistry {
    override suspend fun registerDevice(
        relayUrl: String,
        name: String,
        platform: String,
        deviceId: String?,
        hostCertB64: String?,
    ): RelayDeviceRegistration = error("unexpected relay network")
    override suspend fun connectToDevice(relayUrl: String, deviceId: String, password: String, transport: String?): RelayDeviceConnection =
        error("unexpected relay network")
    override suspend fun rotatePassword(relayUrl: String, deviceId: String, password: String): String = error("unexpected relay network")
    override suspend fun connectWithSupportCode(relayUrl: String, code: String): RelaySupportConnection = error("unexpected relay network")
    override suspend fun createSupportCode(relayUrl: String, deviceId: String, token: String): RelaySupportCode =
        error("unexpected relay network")
    override suspend fun createInvitation(): Result<SessionInvitation> = error("unexpected relay network")
    override suspend fun setDevicePinned(relayUrl: String, deviceId: String, token: String, pinned: Boolean): Unit =
        error("unexpected relay network")
    override suspend fun listDevices(relayUrl: String): List<RelayDeviceInfo> = error("unexpected relay network")
    override suspend fun heartbeat(relayUrl: String, deviceId: String, token: String): Boolean = error("unexpected relay network")
    override suspend fun fetchPendingSession(relayUrl: String, deviceId: String, token: String): RelayPendingSession? =
        error("unexpected relay network")
}

// Public X.509 test certificate reused from PairingImportParserTest. It is never
// sent to a network or granted authority on a real computer.
private const val NATIVE_CERTIFICATE =
    "MIIDDTCCAfWgAwIBAgIUIO2Td/z75HAaY5OGN+1tWr51cg4wDQYJKoZIhvcNAQELBQAwFjEUMBIGA1UEAwwLbHVtaW5hLXRlc3QwHhcNMjYwOT" +
        "E3MDY1ODU5WhcNMjYwOTE5MDY1ODU5WjAWMRQwEgYDVQQDDAtsdW1pbmEtdGVzdDCCASIwDQYJKoZIhvcNAQEBBQADggEPADCCAQoCggEBAJmf" +
        "mYCaErDoROyqcYuYqKgfyGNk4zM2KJ4T0otKFci1gh1yNCnt70e2mHZ7BIdDvwNM/Fyv+ZHPc1NRHAC/fbywCWFvdYwHvn1L5izTHQSjKpCOYR" +
        "Ntk8szKm7eU0Sg3569BPJk5SzPA7zjwVYheQ95+gyGlsAQchZcTYnG+KMivOaob1e8vWKSvTw+JSBuMLnX0P9pyGgqlZd534YxsYtrlRw13Jvw" +
        "Kx43hZGmpFNPvOfnCxMX3UJOpKHnjOMeKCHVyq9aE+v463fZmToaC8yiAFFF1+gRbrlI8JskUAHObirdlpmiMc00qFKBh6K+m5mAsa9g9jt4iF" +
        "sGJN+RLokCAwEAAaNTMFEwHQYDVR0OBBYEFH0C291pc316eDdrc9JZgT1K+UjKMB8GA1UdIwQYMBaAFH0C291pc316eDdrc9JZgT1K+UjKMA8G" +
        "A1UdEwEB/wQFMAMBAf8wDQYJKoZIhvcNAQELBQADggEBAA6dDxpJGkrBQGo5ZGbKNHy7inUvUNG8oaUMujT56qrS2cqi5QgXRlHrMPz4Kpjuwj" +
        "zf3a6STXVNxLu+H7D2/yz3n80Q54ura9MQBsdtNJvdb83NqPULyJ+Kazy350F/omMDLxgc/dkpR6P2CO+5h1Ag/w+a5GE6P9TmmCREXp1iLCfy" +
        "2S/+eN894i6L//JbVjgy2w3zv1r25FXkRTB0xCVVSmE8tUCdc0auOxOtjQbZ2OOW0YXstvUM+gR6mT/C6RZdM2IuifkBK2mal3Wzdnz5iYJfsd" +
        "BzruNhTUM+gR6mD+RPutY9HlY+cRHjSf9FgmBqWE0r08uFd9nomlo8dP9dO7Q="

private const val BROWSER_INVITATION =
    "https://viewer.example.test/screen/#code=123456&device=123456789&key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA%3D" +
        "&relay=https%3A%2F%2Frelay.example.test"
