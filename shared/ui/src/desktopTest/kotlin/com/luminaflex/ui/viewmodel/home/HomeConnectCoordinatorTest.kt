package com.luminaflex.ui.viewmodel.home

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.luminaflex.connectivity.rdp.RdpMachineStore
import com.luminaflex.connectivity.relay.RelayBootstrapClient
import com.luminaflex.connectivity.relay.RelayDeviceConnection
import com.luminaflex.connectivity.relay.RelayDeviceInfo
import com.luminaflex.connectivity.relay.RelayDeviceRegistration
import com.luminaflex.connectivity.relay.RelayDeviceRegistry
import com.luminaflex.connectivity.relay.RelayPendingSession
import com.luminaflex.connectivity.relay.RelaySupportCode
import com.luminaflex.connectivity.relay.RelaySupportConnection
import com.luminaflex.connectivity.vnc.VncMachineStore
import com.luminaflex.domain.db.LuminaDatabase
import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.RdpMachine
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.domain.model.SessionInvitation
import com.luminaflex.domain.model.SshTunnelConfig
import com.luminaflex.domain.model.StreamMetrics
import com.luminaflex.domain.model.VncMachine
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.domain.repository.HostRepository
import com.luminaflex.domain.repository.SessionRepository
import com.luminaflex.domain.security.CredentialVault
import com.luminaflex.ui.viewmodel.session.FakeConfigRepository
import com.luminaflex.ui.viewmodel.session.NoOpHostRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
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
            credentialVault = vault,
            relayDeviceRegistry = ThrowingRelayRegistry,
            relayBootstrapClient = RelayBootstrapClient(configRepository),
            vncMachineStore = VncMachineStore(sessionRepository, NoOpHostRepository()),
            rdpMachineStore = RdpMachineStore(sessionRepository, NoOpHostRepository()),
        )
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

/** Minimal in-memory [SessionRepository]; machine stores read profiles through it. */
private class FakeSessionRepository : SessionRepository {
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
