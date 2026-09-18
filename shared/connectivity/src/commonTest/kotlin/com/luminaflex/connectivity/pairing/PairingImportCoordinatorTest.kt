package com.luminaflex.connectivity.pairing

import com.luminaflex.domain.model.ConnectionProfile
import com.luminaflex.domain.model.DeviceTrustRecord
import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.domain.repository.ConfigRepository
import com.luminaflex.domain.repository.DeviceTrustRepository
import com.luminaflex.domain.repository.HostRepository
import com.luminaflex.domain.repository.SessionRepository
import com.luminaflex.domain.model.NegotiatedSession
import com.luminaflex.domain.model.StreamMetrics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PairingImportCoordinatorTest {
    @Test
    fun repeatedImportDoesNotRewriteEquivalentState() = runBlocking {
        val fixture = Fixture()
        val coordinator = fixture.coordinator()

        assertTrue(coordinator.importPairing(pairingTestLink()).isSuccess)
        assertTrue(coordinator.importPairing(pairingTestLink()).isSuccess)

        assertEquals(1, fixture.hosts.upsertCalls)
        assertEquals(1, fixture.config.updates)
        assertEquals(1, fixture.credentials.writes)
        assertEquals(1, fixture.trust.enrolls)
        assertEquals(1, fixture.sessions.saves)
        assertEquals(1, fixture.hosts.values.size)
        assertEquals(1, fixture.sessions.values.size)
    }

    @Test
    fun profileFailureCompensatesEarlierWrites() = runBlocking {
        val parsed = PairingImportParser.parse(pairingTestLink()).getOrThrow()
        val previousHost = RemoteHost(
            id = parsed.hostId,
            displayName = "Previous name",
            platform = com.luminaflex.domain.model.Platform.LINUX,
            address = "192.0.2.10",
        )
        val previousProfile = ConnectionProfile(
            id = "pairing_${parsed.hostId}",
            name = "Previous name",
            hostId = parsed.hostId,
        )
        val fixture = Fixture()
        fixture.hosts.values[parsed.hostId] = previousHost
        fixture.credentials.values[parsed.hostId] = "previous-secret"
        fixture.sessions.values[previousProfile.id] = previousProfile
        fixture.sessions.failure = IllegalStateException("profile persistence failed")
        val beforeConfig = fixture.config.value

        val result = fixture.coordinator().importPairing(pairingTestLink())

        assertFalse(result.isSuccess)
        assertEquals("profile persistence failed", result.exceptionOrNull()?.message)
        assertEquals(previousHost, fixture.hosts.values[parsed.hostId])
        assertEquals(beforeConfig, fixture.config.value)
        assertEquals("previous-secret", fixture.credentials.values[parsed.hostId])
        assertEquals(previousProfile, fixture.sessions.values[previousProfile.id])
        assertEquals(0, fixture.hosts.removes)
        assertTrue(fixture.trust.values.isEmpty())
    }

    @Test
    fun cancellationCompensatesAndIsStillPropagated() = runBlocking {
        val fixture = Fixture()
        fixture.sessions.failure = CancellationException("import cancelled")

        assertFailsWith<CancellationException> {
            fixture.coordinator().importPairing(pairingTestLink())
        }

        assertTrue(fixture.hosts.values.isEmpty())
        assertEquals(LuminaConfig(), fixture.config.value)
        assertTrue(fixture.credentials.values.isEmpty())
        assertTrue(fixture.trust.values.isEmpty())
        assertTrue(fixture.sessions.values.isEmpty())
    }

    @Test
    fun failedCompensationReturnsExplicitRecoveryError() = runBlocking {
        val fixture = Fixture()
        fixture.sessions.failure = IllegalStateException("profile persistence failed")
        fixture.hosts.failureOnRemove = IllegalStateException("host removal failed")

        val result = fixture.coordinator().importPairing(pairingTestLink())

        val recovery = result.exceptionOrNull() as? PairingImportRecoveryException
            ?: error("expected explicit recovery error")
        assertEquals(1, recovery.rollbackFailures.size)
        assertEquals("host removal failed", recovery.rollbackFailures.single().message)
    }

    @Test
    fun rollbackOnlyTouchesStoresWhoseWritesWereAttempted() = runBlocking {
        val fixture = Fixture()
        fixture.hosts.failureOnUpsert = IllegalStateException("host persistence failed")

        val result = fixture.coordinator().importPairing(pairingTestLink())

        assertFalse(result.isSuccess)
        assertEquals("host persistence failed", result.exceptionOrNull()?.message)
        assertEquals(1, fixture.hosts.removes)
        assertEquals(0, fixture.config.updates)
        assertEquals(0, fixture.credentials.deletes)
        assertEquals(0, fixture.trust.restores)
        assertEquals(0, fixture.sessions.deletes)
    }

    @Test
    fun skippedStoresAreNotRewrittenWhenLaterProfilePersistenceFails() = runBlocking {
        val fixture = Fixture()
        assertTrue(fixture.coordinator().importPairing(pairingTestLink()).isSuccess)
        val parsed = PairingImportParser.parse(pairingTestLink()).getOrThrow()
        val profileId = "pairing_${parsed.hostId}"
        val previousProfile = fixture.sessions.values.getValue(profileId)
        val externallyRenamedProfile = previousProfile.copy(name = "Externally renamed")
        fixture.sessions.values[profileId] = externallyRenamedProfile
        fixture.sessions.failure = IllegalStateException("profile persistence failed")

        val result = fixture.coordinator().importPairing(pairingTestLink())

        assertFalse(result.isSuccess)
        assertEquals("profile persistence failed", result.exceptionOrNull()?.message)
        assertEquals(1, fixture.hosts.upsertCalls)
        assertEquals(1, fixture.config.updates)
        assertEquals(1, fixture.credentials.writes)
        assertEquals(1, fixture.trust.enrolls)
        assertEquals(0, fixture.trust.restores)
        assertEquals(0, fixture.credentials.deletes)
        assertEquals(3, fixture.sessions.saves)
        assertEquals(0, fixture.sessions.deletes)
        assertEquals(externallyRenamedProfile, fixture.sessions.values[profileId])
    }

    private class Fixture(
        val config: FakeConfigRepository = FakeConfigRepository(LuminaConfig()),
        val hosts: FakeHostRepository = FakeHostRepository(),
        val sessions: FakeSessionRepository = FakeSessionRepository(),
        val credentials: FakeCredentialRepository = FakeCredentialRepository(),
    ) {
        val trust: FakeDeviceTrustRepository = FakeDeviceTrustRepository()

        fun coordinator() = PairingImportCoordinator(config, hosts, sessions, credentials, trust)
    }
}

private class FakeDeviceTrustRepository : DeviceTrustRepository {
    val values = linkedMapOf<Pair<String, String>, Pair<DeviceTrustRecord, String>>()
    var enrolls = 0
    var restores = 0

    override suspend fun list(hostId: String): List<DeviceTrustRecord> = values.values
        .map { it.first }
        .filter { it.hostId == hostId }

    override suspend fun get(hostId: String, deviceId: String): DeviceTrustRecord? =
        values[hostId to deviceId]?.first

    override suspend fun enroll(record: DeviceTrustRecord, credential: String): DeviceTrustRecord {
        enrolls += 1
        values[record.hostId to record.deviceId] = record.copy(
            createdAtEpochMs = if (record.createdAtEpochMs == 0L) 1L else record.createdAtEpochMs,
            updatedAtEpochMs = if (record.updatedAtEpochMs == 0L) 1L else record.updatedAtEpochMs,
        ) to credential
        return values.getValue(record.hostId to record.deviceId).first
    }

    override suspend fun restore(
        record: DeviceTrustRecord?,
        credential: String?,
        hostId: String,
        deviceId: String,
    ) {
        restores += 1
        values.remove(hostId to deviceId)
        if (record != null) values[hostId to deviceId] = record to requireNotNull(credential)
    }

    override suspend fun revoke(hostId: String, deviceId: String): DeviceTrustRecord =
        requireNotNull(values[hostId to deviceId]).first.copy(status = com.luminaflex.domain.model.DeviceTrustStatus.REVOKED)

    override suspend fun delete(hostId: String, deviceId: String) {
        values.remove(hostId to deviceId)
    }

    override suspend fun rotate(hostId: String, deviceId: String, credential: String): DeviceTrustRecord {
        val existing = requireNotNull(values[hostId to deviceId])
        val rotated = existing.first.copy(credentialVersion = existing.first.credentialVersion + 1)
        values[hostId to deviceId] = rotated to credential
        return rotated
    }

    override suspend fun credentialForHost(hostId: String): String? = values.values
        .filter { it.first.hostId == hostId && it.first.status == com.luminaflex.domain.model.DeviceTrustStatus.ACTIVE }
        .singleOrNull()?.second

    override suspend fun credentialForDevice(hostId: String, deviceId: String): String? =
        values[hostId to deviceId]?.takeIf {
            it.first.status == com.luminaflex.domain.model.DeviceTrustStatus.ACTIVE
        }?.second
}

private class FakeConfigRepository(initial: LuminaConfig) : ConfigRepository {
    private val state = MutableStateFlow(initial)
    var updates = 0
        private set
    val value: LuminaConfig get() = state.value

    override fun observeConfig(): Flow<LuminaConfig> = state

    override suspend fun getConfig(): LuminaConfig = state.value

    override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) {
        updates += 1
        state.value = transform(state.value)
    }

    override suspend fun loadFromYaml(yaml: String): LuminaConfig = state.value

    override suspend fun exportToYaml(): String = ""
}

private class FakeHostRepository : HostRepository {
    val values = linkedMapOf<String, RemoteHost>()
    var upsertCalls = 0
        private set
    var removes = 0
        private set
    var failureOnRemove: Throwable? = null
    var failureOnUpsert: Throwable? = null

    override fun observeHosts(): Flow<List<RemoteHost>> = MutableStateFlow(values.values.toList())

    override suspend fun getHost(id: String): RemoteHost? = values[id]

    override suspend fun upsertHost(host: RemoteHost) {
        upsertCalls += 1
        failureOnUpsert?.let { throw it }
        values[host.id] = host
    }

    override suspend fun removeHost(id: String) {
        removes += 1
        failureOnRemove?.let { throw it }
        values.remove(id)
    }

    override suspend fun discoverLocalHosts(): List<RemoteHost> = values.values.toList()

    override suspend fun publishDiscovered(hosts: List<RemoteHost>) = Unit
}

private class FakeSessionRepository : SessionRepository {
    val values = linkedMapOf<String, ConnectionProfile>()
    var saves = 0
        private set
    var failure: Throwable? = null
    var deletes = 0

    override fun observeActiveSession(): Flow<NegotiatedSession?> = MutableStateFlow(null)

    override fun observeMetrics(): Flow<StreamMetrics> = MutableStateFlow(StreamMetrics())

    override suspend fun getProfiles(): List<ConnectionProfile> = values.values.toList()

    override suspend fun saveProfile(profile: ConnectionProfile) {
        saves += 1
        val pendingFailure = failure
        failure = null
        pendingFailure?.let { throw it }
        values[profile.id] = profile
    }

    override suspend fun deleteProfile(id: String) {
        deletes += 1
        values.remove(id)
    }
}

private class FakeCredentialRepository : PairingCredentialRepository {
    val values = linkedMapOf<String, String>()
    var writes = 0
        private set
    var deletes = 0

    override suspend fun read(hostId: String): String? = values[hostId]

    override suspend fun write(hostId: String, displayName: String, credential: String) {
        writes += 1
        values[hostId] = credential
    }

    override suspend fun delete(hostId: String) {
        deletes += 1
        values.remove(hostId)
    }
}
