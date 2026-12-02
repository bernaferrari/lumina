package com.lumina.ui.viewmodel.session

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.lumina.connectivity.usecase.ConnectToHostUseCase
import com.lumina.connectivity.vnc.VncMachineStore
import com.lumina.domain.connectivity.HostEndpointResolver
import com.lumina.domain.db.LuminaDatabase
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.NegotiatedSession
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.model.SshTunnelConfig
import com.lumina.domain.model.StreamMetrics
import com.lumina.domain.repository.ConfigRepository
import com.lumina.domain.repository.HostRepository
import com.lumina.domain.repository.MachineLifecycleRepository
import com.lumina.domain.repository.SessionRepository
import com.lumina.domain.security.CredentialVault
import com.lumina.domain.security.SecretCipherBackend
import com.lumina.domain.usecase.NegotiateCapabilitiesUseCase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Session connect coordinator credential handling (tests#1): the one-time
 * inline-SSH-password migration into the vault, and the resolveProfile fallback
 * chain (store profile → saved profile → synthesized).
 *
 * Uses the REAL [CredentialVault] over an in-memory SQLite database — the same
 * pattern as CredentialVaultTest — plus in-memory repository fakes. The connect
 * use case is real but never invoked; these tests never negotiate a session.
 */
class SessionConnectCoordinatorTest {
    private fun newVault(): CredentialVault {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        LuminaDatabase.Schema.create(driver)
        return CredentialVault(LuminaDatabase(driver))
    }

    private fun newCoordinator(
        vault: CredentialVault,
        profiles: MutableList<ConnectionProfile>,
        config: LuminaConfig = LuminaConfig(),
        configRepository: ConfigRepository = FakeConfigRepository(config),
        savedHosts: com.lumina.ui.testing.MemorySavedHostRepository = com.lumina.ui.testing.MemorySavedHostRepository(),
    ): SessionConnectCoordinator {
        val sessionRepository = FakeSessionRepository(profiles)
        return SessionConnectCoordinator(
            connectToHost =
            ConnectToHostUseCase(
                configRepository,
                NegotiateCapabilitiesUseCase(configRepository),
                ThrowingEndpointResolver,
            ),
            sessionRepository = sessionRepository,
            vncMachineStore = VncMachineStore(sessionRepository, sessionRepository),
            configRepository = configRepository,
            credentialVault = vault,
            hostRepository = NoOpHostRepository(),
            savedHostRepository = savedHosts,
        )
    }

    @Test
    fun authenticatedConnectionUpdatesHistoryAndPreservesSavedMetadata() = runBlocking {
        val config = FakeConfigRepository(LuminaConfig())
        val saved = com.lumina.ui.testing.MemorySavedHostRepository()
        saved.upsert(com.lumina.domain.model.SavedHost("box", "box", "My computer", notes = "Keep these notes"))
        val coordinator = newCoordinator(newVault(), mutableListOf(), configRepository = config, savedHosts = saved)
        assertEquals("My computer", coordinator.resolveProfile("box").name)
        assertNull(config.getConfig().viewer.lastConnectedHostId)
        coordinator.recordSuccessfulConnection("box", "My computer")
        assertEquals("box", config.getConfig().viewer.lastConnectedHostId)
        assertEquals("My computer", config.getConfig().viewer.lastConnectedHostName)
        kotlin.test.assertNotNull(config.getConfig().viewer.lastConnectedAt["box"])
        kotlin.test.assertNotNull(saved.getByHostId("box")?.lastConnected)
        assertEquals("Keep these notes", saved.getByHostId("box")?.notes)
    }

    @Test
    fun profileWithoutSshTunnelDoesNotReadAnUnavailableOldSshCredential() = runBlocking {
        val savedSeal = SecretCipherBackend.seal
        val savedOpen = SecretCipherBackend.open
        try {
            // This is a stored native envelope with no native backend yet, the
            // same startup boundary as an app reopened after pairing.
            SecretCipherBackend.seal = { it.copyOf() }
            SecretCipherBackend.open = null
            val vault = newVault()
            val profile = ConnectionProfile(id = "cert_fixture", hostId = "cert_fixture", name = "Paired computer")
            vault.saveSshPassword(profile.id, profile.name, "test-only")
            val profiles = mutableListOf(profile)
            val coordinator = newCoordinator(vault, profiles)
            assertEquals(profile, coordinator.resolveProfile(profile.hostId))
            assertEquals(listOf(profile), profiles)
        } finally {
            SecretCipherBackend.seal = savedSeal
            SecretCipherBackend.open = savedOpen
        }
    }

    @Test
    fun sunshineUsesOnlyAnUnambiguousAlreadyTrustedComputer() = runBlocking {
        val base = LuminaConfig()
        val id = "cert_box"
        val config = base.copy(
            connectivity = base.connectivity.copy(preconnectHosts = listOf("$id@192.168.18.205:4433")),
            security = base.security.copy(
                pairingCertificates = mapOf(id to "pairing"),
                trustedCertFingerprints = mapOf(id to "fingerprint"),
            ),
        )
        val vault = newVault()
        assertEquals(id, newCoordinator(vault, mutableListOf(), config).pairedHostForSunshine("192.168.18.205:47989"))
        // Another Sunshine instance on the same IP keeps its explicit port and identity.
        assertNull(newCoordinator(vault, mutableListOf(), config).pairedHostForSunshine("192.168.18.205:49000"))
        assertNull(newCoordinator(vault, mutableListOf(), config).pairedHostForSunshine("192.168.18.206"))
        assertNull(newCoordinator(vault, mutableListOf(), config.copy(security = base.security)).pairedHostForSunshine("192.168.18.205"))
        val conflict = config.copy(
            connectivity = config.connectivity.copy(
                preconnectHosts = config.connectivity.preconnectHosts + "cert_other@192.168.18.205:4433",
            ),
            security = config.security.copy(
                pairingCertificates = config.security.pairingCertificates + ("cert_other" to "other"),
                trustedCertFingerprints = config.security.trustedCertFingerprints + ("cert_other" to "other"),
            ),
        )
        assertNull(newCoordinator(vault, mutableListOf(), conflict).pairedHostForSunshine("192.168.18.205"))
    }

    @Test
    fun migrationMovesInlineSshPasswordIntoVaultAndSanitizesProfile() = runBlocking {
        val vault = newVault()
        val profiles = mutableListOf<ConnectionProfile>()
        val coordinator = newCoordinator(vault, profiles)
        profiles.add(
            ConnectionProfile(
                id = "host_1",
                name = "Office",
                hostId = "host-1",
                sshTunnel =
                SshTunnelConfig(
                    host = "jump.example.com",
                    username = "bernardo",
                    password = "inline-secret",
                ),
            ),
        )

        val resolved = coordinator.resolveProfile("host-1")

        // Password migrated into the vault under the profile id.
        assertEquals("inline-secret", vault.sshPassword("host_1"))
        // The sanitized profile was re-saved with the inline password nulled…
        assertEquals(1, profiles.size)
        assertNull(profiles.single().sshTunnel?.password)
        // …and the resolved profile is hydrated back from the vault.
        assertEquals("inline-secret", resolved.sshTunnel?.password)
    }

    @Test
    fun secondResolveIsANoOpMigration() = runBlocking {
        val vault = newVault()
        val profiles = mutableListOf<ConnectionProfile>()
        val coordinator = newCoordinator(vault, profiles)
        profiles.add(
            ConnectionProfile(
                id = "host_1",
                name = "Office",
                hostId = "host-1",
                sshTunnel =
                SshTunnelConfig(
                    host = "jump.example.com",
                    username = "bernardo",
                    password = "inline-secret",
                ),
            ),
        )
        coordinator.resolveProfile("host-1")
        val savedAfterFirst = profiles.toList()

        coordinator.resolveProfile("host-1")

        // No further writes once the profile is sanitized.
        assertEquals(savedAfterFirst, profiles)
        assertEquals("inline-secret", vault.sshPassword("host_1"))
    }

    @Test
    fun blankInlinePasswordNeverTriggersMigration() = runBlocking {
        val vault = newVault()
        val profiles = mutableListOf<ConnectionProfile>()
        val coordinator = newCoordinator(vault, profiles)
        profiles.add(
            ConnectionProfile(
                id = "host_1",
                name = "Office",
                hostId = "host-1",
                sshTunnel = SshTunnelConfig(host = "jump.example.com", username = "bernardo"),
            ),
        )

        val resolved = coordinator.resolveProfile("host-1")

        assertNull(vault.sshPassword("host_1"))
        assertNull(resolved.sshTunnel?.password)
    }

    @Test
    fun resolveProfileFallsBackThroughStoreSavedAndSynthesizedProfiles() = runBlocking {
        val vault = newVault()

        // 1. Store profile wins when present.
        val storeProfiles = mutableListOf<ConnectionProfile>()
        val viaStore = newCoordinator(vault, storeProfiles)
        storeProfiles.add(
            ConnectionProfile(id = "vnc_x", name = "Stored Card", hostId = "vnc://mac.local:5900"),
        )
        assertEquals("Stored Card", viaStore.resolveProfile("vnc://mac.local:5900").name)

        // 2. Saved profile matched by id when no store entry exists.
        val savedProfiles = mutableListOf<ConnectionProfile>()
        val viaSaved = newCoordinator(vault, savedProfiles)
        savedProfiles.add(ConnectionProfile(id = "host_9", name = "Saved Name", hostId = "host-9"))
        assertEquals("Saved Name", viaSaved.resolveProfile("host_9").name)

        // 3. Nothing saved — profile is synthesized for the raw host id.
        val noneProfiles = mutableListOf<ConnectionProfile>()
        val synthesized = newCoordinator(vault, noneProfiles)
        val profile = synthesized.resolveProfile("10.0.0.7")
        assertEquals("10.0.0.7", profile.name)
        assertEquals("host_10.0.0.7", profile.id)
    }
}

/** Never-invoked endpoint resolver guard for the unused connect use case. */
private object ThrowingEndpointResolver : HostEndpointResolver {
    override suspend fun resolve(hostId: String, profile: ConnectionProfile): Nothing =
        throw AssertionError("resolve must not be invoked by resolveProfile tests")
}

/** Minimal in-memory [SessionRepository] over a mutable profile list. */
private class FakeSessionRepository(private val profiles: MutableList<ConnectionProfile>) :
    SessionRepository,
    MachineLifecycleRepository {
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
        rdpPassword: String?,
    ): Unit = saveProfile(profile)

    override suspend fun deleteMachineCascade(hostId: String) {
        profiles.removeAll { it.hostId == hostId || it.id == hostId }
    }

    override suspend fun profileForHostId(hostId: String): ConnectionProfile? =
        profiles.find { it.hostId == hostId } ?: profiles.find { it.id == hostId }
}

/** No-op [HostRepository]; resolveProfile never mutates hosts through machine stores here. */
internal class NoOpHostRepository : HostRepository {
    override fun observeHosts(): Flow<List<RemoteHost>> = MutableStateFlow(emptyList())

    override suspend fun getHost(id: String): RemoteHost? = null

    override suspend fun upsertHost(host: RemoteHost) = Unit

    override suspend fun removeHost(id: String) = Unit

    override suspend fun discoverLocalHosts(): List<RemoteHost> = emptyList()

    override suspend fun publishDiscovered(hosts: List<RemoteHost>) = Unit
}

/** In-memory [ConfigRepository], mirroring RelayCreateInvitationTest's fake. */
internal class FakeConfigRepository(initial: LuminaConfig) : ConfigRepository {
    private val flow = MutableStateFlow(initial)

    override fun observeConfig(): Flow<LuminaConfig> = flow

    override suspend fun getConfig(): LuminaConfig = flow.value

    override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
        flow.value = transform(flow.value)
    }

    override suspend fun loadFromYaml(yaml: String): LuminaConfig = flow.value

    override suspend fun exportToYaml(): String = ""
}
