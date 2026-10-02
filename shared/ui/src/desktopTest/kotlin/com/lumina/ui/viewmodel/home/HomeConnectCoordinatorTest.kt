package com.lumina.ui.viewmodel.home

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.lumina.connectivity.rdp.RdpMachineStore
import com.lumina.connectivity.relay.RelayBootstrapClient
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
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.RdpMachine
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.SavedHost
import com.lumina.domain.model.SessionInvitation
import com.lumina.domain.model.SshTunnelConfig
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.model.VncMachine
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.repository.HostRepository
import com.lumina.domain.repository.MachineLifecycleRepository
import com.lumina.domain.repository.SavedHostRepository
import com.lumina.domain.repository.SessionRepository
import com.lumina.domain.security.CredentialVault
import com.lumina.ui.viewmodel.session.FakeConfigRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/**
 * Home connect coordinator credential side effects (tests#1):
 *  - updateSshCredential's blank-password-preserves-existing-vault contract;
 *  - disabled tunnel removes the vault entry;
 *  - saveRdpMachine writes the RDP password to the vault;
 *  - deleteVncMachine / deleteRdpMachine clear both credential rows;
 *  - prepareRelayDeviceConnect persists relay password + last-host bookkeeping.
 *
 * Uses the REAL [CredentialVault] over an in-memory SQLite database plus
 * in-memory repository fakes (same pattern as SessionConnectCoordinatorTest).
 */
class HomeConnectCoordinatorTest {
    private fun newVault(): CredentialVault {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        LuminaDatabase.Schema.create(driver)
        return CredentialVault(LuminaDatabase(driver))
    }

    private fun newCoordinator(vault: CredentialVault): HomeConnectCoordinator = newCoordinator(vault, FakeConfigRepository(LuminaConfig()))

    private fun newCoordinator(vault: CredentialVault, configRepository: ConfigRepository): HomeConnectCoordinator {
        val sessionRepository = FakeSessionRepository()
        return HomeConnectCoordinator(
            configRepository = configRepository,
            hostRepository = RecordingHostRepository(),
            sessionRepository = sessionRepository,
            machineLifecycleRepository = sessionRepository,
            savedHostsRepository = NoOpSavedHostRepository(),
            credentialVault = vault,
            relayDeviceRegistry = ThrowingRelayRegistry,
            relayBootstrapClient = RelayBootstrapClient(configRepository),
            vncMachineStore = VncMachineStore(sessionRepository, sessionRepository),
            rdpMachineStore = RdpMachineStore(sessionRepository, sessionRepository),
        )
    }

    @Test
    fun invitationPreviewDoesNotChangeRelayOrPersistAccessCode() = runBlocking {
        val config = FakeConfigRepository(LuminaConfig())
        val coordinator = newCoordinator(newVault(), config)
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
        val coordinator = newCoordinator(newVault(), config)
        assertFailsWith<IllegalArgumentException> {
            coordinator.applyInvitation(SessionInvitation("123456789", relayUrl = "file:///tmp/relay"))
        }
        assertEquals("https://trusted.example", config.getConfig().connectivity.relayUrl)
    }

    @Test
    fun cancelledInvitationUpdatePropagatesWithoutConnecting() = runBlocking {
        val base = FakeConfigRepository(LuminaConfig())
        val cancelled = object : ConfigRepository by base {
            override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig): Unit =
                throw CancellationException("cancelled confirmation")
        }
        assertFailsWith<CancellationException> {
            newCoordinator(newVault(), cancelled).applyInvitation(
                SessionInvitation("123456789", relayUrl = "https://relay.example"),
            )
        }
        assertNull(base.getConfig().connectivity.relayUrl)
    }

    @Test
    fun saveVncMachineStoresSshPasswordAndBlankEditPreservesVaultValue() = runBlocking {
        val vault = newVault()
        val coordinator = newCoordinator(vault)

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
        val vault = newVault()
        val coordinator = newCoordinator(vault)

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
        val vault = newVault()
        val coordinator = newCoordinator(vault)
        val machine =
            RdpMachine(id = "rdp-1", name = "Windows Box", host = "10.0.0.9", username = "admin")

        coordinator.saveRdpMachine(machine, password = "rdp-secret")

        assertEquals("rdp-secret", vault.password("rdp://10.0.0.9:3389"))
    }

    @Test
    fun deleteMachinesClearBothProtocolAndPasswordRows() = runBlocking {
        val vault = newVault()
        val coordinator = newCoordinator(vault)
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
    fun prepareRelayDeviceConnectPersistsRelayPasswordAndLastHost() = runBlocking {
        val vault = newVault()
        val configRepository = FakeConfigRepository(LuminaConfig())
        val coordinator = newCoordinator(vault, configRepository)

        coordinator.prepareRelayDeviceConnect("123456789", "relay-pass", "Bernardos Mac")

        assertEquals("relay-pass", vault.password("123456789"))
        val viewer = configRepository.getConfig().viewer
        assertEquals("123456789", viewer.lastConnectedHostId)
        assertEquals("Bernardos Mac", viewer.lastConnectedHostName)
        assertEquals("relay-pass", viewer.relayConnectPassword)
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

/** Minimal in-memory [SessionRepository] + [MachineLifecycleRepository]; machine stores go through both. */
private class FakeSessionRepository :
    SessionRepository,
    MachineLifecycleRepository {
    private val profiles = mutableListOf<ConnectionProfile>()

    override fun observeActiveSession(): Flow<NegotiatedSession?> = MutableStateFlow(null)

    override fun observeMetrics(): Flow<StreamMetrics> = MutableStateFlow(StreamMetrics())

    override suspend fun getProfiles(): List<ConnectionProfile> = profiles.toList()

    override suspend fun saveProfile(profile: ConnectionProfile) {
        profiles.removeAll { it.id == profile.id }
        profiles.add(profile)
    }

    override suspend fun deleteProfile(id: String) {
        profiles.removeAll { it.id == id }
    }

    override suspend fun saveMachineAtomic(
        profile: ConnectionProfile,
        host: RemoteHost?,
        vncPassword: String?,
        sshPassword: String?,
    ): Unit = saveProfile(profile)

    override suspend fun deleteMachineCascade(hostId: String) {
        profiles.removeAll { it.hostId == hostId || it.id == hostId }
    }

    override suspend fun profileForHostId(hostId: String): ConnectionProfile? =
        profiles.find { it.hostId == hostId } ?: profiles.find { it.id == hostId }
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
