package com.lumina.ui.viewmodel.home

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.lumina.connectivity.rdp.RdpMachineStore
import com.lumina.connectivity.registry.HostRegistry
import com.lumina.connectivity.relay.RelayBootstrapClient
import com.lumina.connectivity.relay.RelayDeviceConnection
import com.lumina.connectivity.relay.RelayDeviceInfo
import com.lumina.connectivity.relay.RelayDeviceRegistration
import com.lumina.connectivity.relay.RelayDeviceRegistry
import com.lumina.connectivity.relay.RelayPendingSession
import com.lumina.connectivity.relay.RelaySupportCode
import com.lumina.connectivity.relay.RelaySupportConnection
import com.lumina.connectivity.resolver.DefaultHostEndpointResolver
import com.lumina.connectivity.tailscale.TailscaleProbe
import com.lumina.connectivity.vnc.VncMachineStore
import com.lumina.connectivity.wireguard.WireGuardProbe
import com.lumina.domain.db.LuminaDatabase
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.RdpMachine
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.SavedHost
import com.lumina.domain.model.SessionInvitation
import com.lumina.domain.model.SshTunnelConfig
import com.lumina.domain.model.VncMachine
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.repository.HostRepository
import com.lumina.domain.repository.SavedHostRepository
import com.lumina.domain.repository.SqlDelightSessionRepository
import com.lumina.domain.security.CredentialVault
import com.lumina.engine.rust.RustEngineBridge
import com.lumina.ui.relay.RelayDevicePresence
import com.lumina.ui.relay.RelayHostSessionWatcher
import com.lumina.ui.viewmodel.session.FakeConfigRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class HomeConnectCoordinatorTest {
    @Test
    fun lateRegistrationCannotWriteCredentialsAfterChangingOrClearingTheRelay() = runBlocking {
        for (replacement in listOf("https://b.example", null)) {
            val config = FakeConfigRepository(HomeConnectValidation.withRelayUrl(LuminaConfig(), "https://a.example"))
            val requestStarted = CompletableDeferred<String>()
            val response = CompletableDeferred<RelayDeviceRegistration>()
            val registry = object : RelayDeviceRegistry by ThrowingRelayRegistry {
                override suspend fun registerDevice(
                    relayUrl: String,
                    name: String,
                    platform: String,
                    deviceId: String?,
                    hostCertB64: String?,
                ): RelayDeviceRegistration {
                    requestStarted.complete(relayUrl)
                    return response.await()
                }
            }
            val scope = CoroutineScope(coroutineContext + SupervisorJob())
            val presence = RelayDevicePresence(registry, config, RelayHostSessionWatcher(registry, config, RustEngineBridge()), scope)
            try {
                val inFlight = async { presence.ensureRegistered().getOrThrow() }
                assertEquals("https://a.example", withTimeout(5_000) { requestStarted.await() })
                config.updateConfig { current ->
                    if (replacement ==
                        null
                    ) {
                        HomeConnectValidation.withoutRelay(current)
                    } else {
                        HomeConnectValidation.withRelayUrl(current, replacement)
                    }
                }
                response.complete(
                    RelayDeviceRegistration(deviceId = "123456789", password = "test-password", token = "test-token", name = "Test host"),
                )
                inFlight.await()
                val current = config.getConfig().connectivity
                assertEquals(replacement, current.relayUrl)
                assertNull(current.relayDeviceId)
                assertNull(current.relayDevicePassword)
                assertNull(current.relayDeviceToken)
            } finally {
                presence.clearPresence()
                scope.cancel()
            }
        }
    }

    private fun newDatabase(): LuminaDatabase {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        LuminaDatabase.Schema.create(driver)
        return LuminaDatabase(driver)
    }

    private fun newCoordinator(
        database: LuminaDatabase,
        configRepository: ConfigRepository = FakeConfigRepository(LuminaConfig()),
    ): HomeConnectCoordinator {
        val sessionRepository = SqlDelightSessionRepository(database)
        return HomeConnectCoordinator(
            configRepository = configRepository,
            hostRepository = RecordingHostRepository(),
            sessionRepository = sessionRepository,
            machineLifecycleRepository = sessionRepository,
            savedHostsRepository = NoOpSavedHostRepository(),
            credentialVault = CredentialVault(database),
            relayDeviceRegistry = ThrowingRelayRegistry,
            relayBootstrapClient = RelayBootstrapClient(configRepository),
            vncMachineStore = VncMachineStore(sessionRepository, sessionRepository),
            rdpMachineStore = RdpMachineStore(sessionRepository, sessionRepository),
        )
    }

    @Test
    fun invitationPreviewDoesNotChangeRelayOrPersistAccessCode() = runBlocking {
        val config = FakeConfigRepository(LuminaConfig())
        val coordinator = newCoordinator(newDatabase(), config)
        val preview = coordinator.parseInvitationDeepLink("lumina://connect?deviceId=123456789&relay=https%3A%2F%2Fexample.com&code=ABC123")
        assertEquals("123456789", preview?.deviceId)
        assertNull(config.getConfig().connectivity.relayUrl)
        assertNull(config.getConfig().connectivity.relayDevicePassword)
    }

    @Test
    fun invalidInvitationCannotOverwriteExistingRelay() = runBlocking {
        val config = FakeConfigRepository(
            LuminaConfig().let {
                it.copy(connectivity = it.connectivity.copy(relayUrl = "https://trusted.example"))
            },
        )
        val coordinator = newCoordinator(newDatabase(), config)
        assertFailsWith<IllegalArgumentException> {
            coordinator.applyInvitation(SessionInvitation("123456789", relayUrl = "file:///tmp/relay"))
        }
        assertEquals("https://trusted.example", config.getConfig().connectivity.relayUrl)
    }

    @Test
    fun inviteOnDifferentRelayPreservesHostRegistration() = runBlocking {
        val original = LuminaConfig().let { config ->
            config.copy(
                connectivity = config.connectivity.copy(
                    relayUrl = "https://trusted.example",
                    relayDeviceId = "987654321",
                    relayDeviceToken = "fixture-owner-token",
                ),
            )
        }
        val repository = FakeConfigRepository(original)
        assertFailsWith<IllegalArgumentException> {
            newCoordinator(newDatabase(), repository).applyInvitation(
                SessionInvitation("123456789", relayUrl = "https://relay.example"),
            )
        }
        assertEquals(original, repository.getConfig())
    }

    @Test
    fun pairedInviteUpdatesOnlyTheMatchingRelayAndDevice() = runBlocking {
        val database = newDatabase()
        val profiles = SqlDelightSessionRepository(database)
        val first = ConnectionProfile(
            id = "paired-a",
            name = "A",
            hostId = "paired-a",
            relayDeviceId = "123456789",
            relayUrl = "https://trusted.example",
            relayRoutingPassword = "old-a",
        )
        val second = first.copy(
            id = "paired-b",
            name = "B",
            hostId = "paired-b",
            relayUrl = "https://relay.example",
            relayRoutingPassword = "old-b",
        )
        profiles.saveProfile(first)
        profiles.saveProfile(second)
        val original = LuminaConfig().let {
            it.copy(
                connectivity = it.connectivity.copy(
                    relayUrl = "https://trusted.example",
                    relayDeviceId = "987654321",
                    relayDeviceToken = "fixture-owner-token",
                ),
                security = it.security.copy(pairingCertificates = mapOf("paired-a" to "cert-a", "paired-b" to "cert-b")),
            )
        }
        val repository = FakeConfigRepository(original)
        val coordinator = newCoordinator(database, repository)
        val invite = coordinator.applyInvitation(SessionInvitation("123456789", "fresh-b", "https://relay.example/"))
        assertEquals("paired-b", coordinator.preparePairedInvitation(invite))
        assertEquals("old-a", profiles.getProfiles().single { it.id == first.id }.relayRoutingPassword)
        assertEquals("fresh-b", profiles.getProfiles().single { it.id == second.id }.relayRoutingPassword)
        assertEquals(original, repository.getConfig())
    }

    @Test
    fun saveVncMachineStoresSshPasswordAndBlankEditPreservesVaultValue() = runBlocking {
        val database = newDatabase()
        val vault = CredentialVault(database)
        val coordinator = newCoordinator(database)

        coordinator.saveVncMachine(
            machine("m-1", "vnc://box.local:5900").copy(
                sshTunnel =
                SshTunnelConfig(
                    host = "jump",
                    username = "bernardo",
                    password = "first-secret",
                ),
            ),
        )
        assertEquals("first-secret", vault.sshPassword("m-1"))

        // A later edit with a BLANK password must preserve the existing vault value.
        coordinator.saveVncMachine(
            machine("m-1", "vnc://box.local:5900").copy(
                sshTunnel = SshTunnelConfig(host = "jump", username = "bernardo"),
            ),
        )
        assertEquals("first-secret", vault.sshPassword("m-1"))
    }

    @Test
    fun disabledSshTunnelRemovesVaultEntry() = runBlocking {
        val database = newDatabase()
        val vault = CredentialVault(database)
        val coordinator = newCoordinator(database)

        coordinator.saveVncMachine(
            machine("m-1", "vnc://box.local:5900").copy(
                sshTunnel =
                SshTunnelConfig(
                    host = "jump",
                    username = "bernardo",
                    password = "secret",
                ),
            ),
        )
        assertEquals("secret", vault.sshPassword("m-1"))

        // Tunnel removed entirely → vault entry must be gone.
        coordinator.saveVncMachine(machine("m-1", "vnc://box.local:5900"))
        assertNull(vault.sshPassword("m-1"))
    }

    @Test
    fun saveRdpMachineWritesPasswordToVault() = runBlocking {
        val database = newDatabase()
        val vault = CredentialVault(database)
        val coordinator = newCoordinator(database)
        val machine =
            RdpMachine(id = "rdp-1", name = "Windows Box", host = "10.0.0.9", username = "admin")

        coordinator.saveRdpMachine(machine, password = "rdp-secret")

        assertEquals("rdp-secret", vault.nativePassword(machine.toConnectionProfile(), vnc = false))
    }

    @Test
    fun deleteMachinesClearBothProtocolAndPasswordRows() = runBlocking {
        val database = newDatabase()
        val vault = CredentialVault(database)
        val coordinator = newCoordinator(database)
        val vnc = machine("m-1", "vnc://box.local:5900")
        val rdp =
            RdpMachine(id = "rdp-1", name = "Windows Box", host = "10.0.0.9", username = "admin")
        coordinator.saveVncMachine(
            vnc.copy(sshTunnel = SshTunnelConfig(host = "jump", username = "bernardo", password = "ssh-secret")),
        )
        coordinator.saveRdpMachine(rdp, password = "rdp-secret")

        coordinator.deleteVncMachine(vnc)
        assertNull(vault.vncPassword("vnc://box.local:5900"))
        assertNull(vault.sshPassword("m-1"))

        coordinator.deleteRdpMachine(rdp)
        assertNull(vault.password("rdp://10.0.0.9:3389"))
    }

    @Test
    fun manualRelayComputersKeepTheirOwnPasswordsAndIssuers() = runBlocking {
        val database = newDatabase()
        val vault = CredentialVault(database)
        val configRepository =
            FakeConfigRepository(LuminaConfig().let { it.copy(connectivity = it.connectivity.copy(relayUrl = "https://a.example")) })
        val coordinator = newCoordinator(database, configRepository)
        val first = coordinator.saveRelayComputer("123456789", "pass-a", "Computer A")
        val second = coordinator.saveRelayComputer("987654321", "pass-b", "Computer B")
        configRepository.updateConfig { it.copy(connectivity = it.connectivity.copy(relayUrl = "https://b.example")) }
        val otherIssuer = coordinator.saveRelayComputer("123456789", "pass-c", "Computer C")
        assertNotEquals(first, otherIssuer)

        val observed = mutableListOf<Triple<String, String, String>>()
        val registry = object : RelayDeviceRegistry by ThrowingRelayRegistry {
            override suspend fun connectToDevice(
                relayUrl: String,
                deviceId: String,
                password: String,
                transport: String?,
            ): RelayDeviceConnection {
                observed += Triple(relayUrl, deviceId, password)
                return RelayDeviceConnection("routing-session", "routing-token", relayUrl.replaceFirst("https:", "wss:"))
            }
        }
        val resolver =
            DefaultHostEndpointResolver(
                configRepository,
                HostRegistry(),
                registry,
                TailscaleProbe(),
                WireGuardProbe(),
                credentialVault = vault,
            )
        val profiles = SqlDelightSessionRepository(database).getProfiles().associateBy { it.hostId }
        for (id in listOf(first, second, otherIssuer, first)) resolver.resolve(id, profiles.getValue(id)).getOrThrow()

        assertEquals(
            listOf(
                Triple("https://a.example", "123456789", "pass-a"),
                Triple("https://a.example", "987654321", "pass-b"),
                Triple("https://b.example", "123456789", "pass-c"),
                Triple("https://a.example", "123456789", "pass-a"),
            ),
            observed,
        )
        val viewer = configRepository.getConfig().viewer
        assertNull(viewer.lastConnectedHostId)
        assertNull(viewer.lastConnectedHostName)
        assertNull(viewer.relayConnectPassword)
    }

    private fun machine(id: String, endpoint: String): VncMachine {
        val endpointPart = endpoint.removePrefix("vnc://")
        val host = endpointPart.substringBeforeLast(':')
        val port = endpointPart.substringAfterLast(':').toInt()
        return VncMachine(id = id, name = "Box", host = host, port = port)
    }
}

/** Never-invoked registry guard; these tests never hit the network. */
private object ThrowingRelayRegistry : RelayDeviceRegistry {
    override suspend fun registerDevice(
        relayUrl: String,
        name: String,
        platform: String,
        deviceId: String?,
        hostCertB64: String?,
    ): RelayDeviceRegistration = throw AssertionError("network access is not expected in coordinator tests")

    override suspend fun connectToDevice(relayUrl: String, deviceId: String, password: String, transport: String?): RelayDeviceConnection =
        throw AssertionError("network access is not expected in coordinator tests")

    override suspend fun rotatePassword(relayUrl: String, deviceId: String, password: String): String =
        throw AssertionError("network access is not expected in coordinator tests")

    override suspend fun connectWithSupportCode(relayUrl: String, code: String): RelaySupportConnection =
        throw AssertionError("network access is not expected in coordinator tests")

    override suspend fun createSupportCode(relayUrl: String, deviceId: String, token: String): RelaySupportCode =
        throw AssertionError("network access is not expected in coordinator tests")

    override suspend fun createInvitation(): Result<SessionInvitation> =
        throw AssertionError("network access is not expected in coordinator tests")

    override suspend fun setDevicePinned(relayUrl: String, deviceId: String, token: String, pinned: Boolean) = Unit

    override suspend fun listDevices(relayUrl: String): List<RelayDeviceInfo> = emptyList()

    override suspend fun heartbeat(relayUrl: String, deviceId: String, token: String): Boolean = false

    override suspend fun fetchPendingSession(relayUrl: String, deviceId: String, token: String): RelayPendingSession? = null
}

/** In-memory [HostRepository] recording upserts; assertions stay on vault/config state. */
private class RecordingHostRepository : HostRepository {
    override fun observeHosts(): Flow<List<RemoteHost>> = MutableStateFlow(emptyList())

    override suspend fun getHost(id: String): RemoteHost? = null

    override suspend fun upsertHost(host: RemoteHost) = Unit

    override suspend fun removeHost(id: String) = Unit

    override suspend fun discoverLocalHosts(): List<RemoteHost> = emptyList()

    override suspend fun publishDiscovered(hosts: List<RemoteHost>) = Unit
}

/** No-op [SavedHostRepository]; removeSavedHost is not under test here. */
private class NoOpSavedHostRepository : SavedHostRepository {
    override fun observeSavedHosts(): Flow<List<SavedHost>> = MutableStateFlow(emptyList())

    override suspend fun getAll(): List<SavedHost> = emptyList()

    override suspend fun getById(id: String): SavedHost? = null

    override suspend fun getByHostId(hostId: String): SavedHost? = null

    override suspend fun upsert(host: SavedHost) = Unit

    override suspend fun delete(id: String) = Unit

    override suspend fun deleteByHostId(hostId: String) = Unit
}
