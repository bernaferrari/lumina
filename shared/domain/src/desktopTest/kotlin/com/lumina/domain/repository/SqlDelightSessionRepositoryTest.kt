package com.lumina.domain.repository

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.lumina.domain.db.LuminaDatabase
import com.lumina.domain.model.ConnectionProfile
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RemoteHost
import com.lumina.domain.security.CredentialVault
import com.lumina.domain.security.SECRET_CIPHER_RUST_PREFIX
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqlDelightSessionRepositoryTest {
    @Test
    fun relayRoutingPasswordIsSealedInActualProfileStorage() = runBlocking {
        val db = newDatabase()
        val repository = SqlDelightSessionRepository(db)
        val original = profile("paired").copy(relayRoutingPassword = "private-routing-fixture")
        repository.saveProfile(original)
        val raw = db.connectionProfilesQueries.selectProfileById(original.id).executeAsOne().profile_json
        assertFalse(raw.contains("private-routing-fixture"), "Routing credentials must never enter profile JSON as plaintext")
        assertEquals(original, SqlDelightSessionRepository(db).getProfiles().single())
    }

    private fun newDatabase(): LuminaDatabase {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        LuminaDatabase.Schema.create(driver)
        return LuminaDatabase(driver)
    }

    private fun profile(id: String, hostId: String = id, name: String = "Machine $id"): ConnectionProfile =
        ConnectionProfile(id = id, name = name, hostId = hostId)

    @Test
    fun unreadableSettingsAndUnavailableCredentialsAreReportedAlongsideHealthyProfiles() = runBlocking {
        val db = newDatabase()
        db.connectionProfilesQueries.upsertProfile(
            id = "good",
            name = "Good",
            host_id = "host-good",
            profile_json = """{"id":"good","name":"Good","hostId":"host-good"}""",
            updated_at = "2024-01-01T00:00:00Z",
        )
        db.connectionProfilesQueries.upsertProfile(
            id = "bad",
            name = "Bad",
            host_id = "host-bad",
            profile_json = "{not-json",
            updated_at = "2024-01-01T00:00:00Z",
        )

        val lockedJson =
            """{"id":"locked","name":"Locked","hostId":"host-locked",""" +
                """"relayRoutingPassword":"${SECRET_CIPHER_RUST_PREFIX}bm9uY2U="}"""
        db.connectionProfilesQueries.upsertProfile(
            id = "locked",
            name = "Locked",
            host_id = "host-locked",
            profile_json = lockedJson,
            updated_at = "2024-01-01T00:00:00Z",
        )

        val read = SqlDelightSessionRepository(db).readSavedProfiles()

        assertEquals(listOf("good"), read.profiles.map { it.id })
        assertEquals(
            setOf(
                UnreadableSavedProfile("bad", "Bad", SavedProfileFailure.InvalidRecord),
                UnreadableSavedProfile("locked", "Locked", SavedProfileFailure.CredentialUnavailable),
            ),
            read.unreadable.toSet(),
        )
        assertFalse(read.toString().contains("bm9uY2U="))
    }

    @Test
    fun profileForHostIdPrefersHostIdRowAndSkipsCorruptRows() = runBlocking {
        val db = newDatabase()
        val repository = SqlDelightSessionRepository(db)
        repository.saveProfile(profile(id = "id-a", hostId = "host-a"))
        repository.saveProfile(profile(id = "host-b", hostId = "host-other", name = "Matched by id"))
        db.connectionProfilesQueries.upsertProfile(
            id = "host-c",
            name = "Corrupt",
            host_id = "host-c",
            profile_json = "{not-json",
            updated_at = "2024-01-01T00:00:00Z",
        )

        assertEquals("host-a", repository.profileForHostId("host-a")?.hostId)
        assertEquals("host-other", repository.profileForHostId("host-b")?.hostId)
        assertNull(repository.profileForHostId("host-c"))
        assertNull(repository.profileForHostId("missing"))
    }

    @Test
    fun duplicateHostProfilesChooseTheNewestValidProfileWithoutDeletingOthers() = runBlocking {
        val db = newDatabase()
        val repository = SqlDelightSessionRepository(db)
        val previous = profile("host_cert_fixture", "cert_fixture", "Previous settings")
        val paired = profile("pairing_cert_fixture", "cert_fixture", "Imported pairing")
        insertProfile(db, previous, "2026-10-12T10:00:00Z")
        insertProfile(db, paired, "2026-10-12T11:00:00Z")

        assertEquals(paired, repository.profileForHostId("cert_fixture"))
        assertEquals(previous, repository.profileForHostId(previous.id), "Explicit profile ids still select that profile")
        db.connectionProfilesQueries.upsertProfile(
            id = "corrupt_latest",
            name = "Corrupt latest",
            host_id = "cert_fixture",
            profile_json = "{not-json",
            updated_at = "2026-10-12T12:00:00Z",
        )
        assertEquals(paired, repository.profileForHostId("cert_fixture"), "An unreadable newer profile does not hide a usable one")
        assertEquals(3, db.connectionProfilesQueries.selectProfileByHostId("cert_fixture").executeAsList().size)
    }

    @Test
    fun duplicateHostProfilesWithMatchingTimesHaveAStableOrder() = runBlocking {
        val db = newDatabase()
        val repository = SqlDelightSessionRepository(db)
        val first = profile("a-profile", "cert_fixture")
        val last = profile("z-profile", "cert_fixture")
        // Reverse insertion order must not become an accidental preference.
        insertProfile(db, last, "2026-10-12T11:00:00Z")
        insertProfile(db, first, "2026-10-12T11:00:00Z")
        assertEquals(first, repository.profileForHostId("cert_fixture"))
        assertEquals(last, repository.profileForHostId(last.id))
    }

    private fun insertProfile(db: LuminaDatabase, profile: ConnectionProfile, updatedAt: String) {
        db.connectionProfilesQueries.upsertProfile(
            id = profile.id,
            name = profile.name,
            host_id = profile.hostId,
            profile_json = Json.encodeToString(profile),
            updated_at = updatedAt,
        )
    }

    @Test
    fun saveMachineAtomicPersistsProfileHostAndCredentials() = runBlocking {
        val db = newDatabase()
        val repository = SqlDelightSessionRepository(db)
        val vault = CredentialVault(db)
        val host = RemoteHost(id = "host-1", displayName = "Office Mac", platform = Platform.MACOS)

        repository.saveMachineAtomic(
            profile = profile(id = "host-1", hostId = "host-1", name = "Office Mac"),
            host = host,
            vncPassword = "vnc-secret",
            sshPassword = "ssh-secret",
        )

        val saved = repository.getProfiles().single()
        assertEquals("Office Mac", saved.name)
        val hostRow = db.hostsQueries.selectById("host-1").executeAsOneOrNull()
        assertEquals("Office Mac", hostRow?.display_name)
        assertEquals("vnc-secret", vault.nativePassword(saved, vnc = true))
        assertEquals("ssh-secret", vault.sshPassword("host-1"))
    }

    @Test
    fun nativeProfilesSharingAnEndpointRetainSeparateCredentials() = runBlocking {
        val db = newDatabase()
        val repository = SqlDelightSessionRepository(db)
        val vault = CredentialVault(db)
        val endpoint = "rdp://desk.example:3389"
        val one = profile(id = "rdp_one", hostId = endpoint, name = "One").copy(rdpUsername = "one")
        val two = profile(id = "rdp_two", hostId = endpoint, name = "Two").copy(rdpUsername = "two")
        repository.saveMachineAtomic(one)
        vault.saveRdpPassword(endpoint, "One", "legacy-password")
        repository.saveMachineAtomic(two, rdpPassword = "other-password")

        assertEquals(one, repository.profileForHostId(one.id))
        assertEquals("legacy-password", vault.nativePassword(one, vnc = false))
        assertEquals("other-password", vault.nativePassword(two, vnc = false))
        repository.deleteProfile(two.id)
        assertNull(repository.profileForHostId(two.id))
        assertNull(vault.nativePassword(two, vnc = false))
        assertEquals("legacy-password", vault.nativePassword(one, vnc = false))

        val edited = one.copy(rdpUsername = "changed")
        repository.saveMachineAtomic(edited)
        vault.saveNativePassword(one, "late-old-password", vnc = false)
        assertNull(vault.nativePassword(one, vnc = false))
        assertNull(vault.nativePassword(edited, vnc = false))
    }

    @Test
    fun sshPasswordStaysWithItsSavedEndpoint() = runBlocking {
        val db = newDatabase()
        val repository = SqlDelightSessionRepository(db)
        val vault = CredentialVault(db)
        val route = com.lumina.domain.model.SshTunnelConfig(
            host = "gateway.example",
            username = "first",
            port = 22,
        )
        val original = profile(id = "machine-1", hostId = "computer-1").copy(sshTunnel = route)
        repository.saveMachineAtomic(original, host = null, sshPassword = "first-secret")

        val renamed = original.copy(name = "Renamed")
        repository.saveMachineAtomic(renamed, host = null)
        assertEquals("first-secret", repository.resolveSshProfile(renamed, vault).sshTunnel?.password)

        val updated = renamed.copy(sshTunnel = route.copy(username = "second"))
        repository.saveMachineAtomic(updated, host = null)
        assertNull(repository.resolveSshProfile(updated, vault).sshTunnel?.password)

        repository.saveMachineAtomic(updated, host = null, sshPassword = "second-secret")
        assertNull(repository.resolveSshProfile(original, vault).sshTunnel?.password)
        assertEquals("second-secret", repository.resolveSshProfile(updated, vault).sshTunnel?.password)
    }

    @Test
    fun deleteMachineCascadeRemovesProfilesHostAndAllCredentialRows() = runBlocking {
        val db = newDatabase()
        val repository = SqlDelightSessionRepository(db)
        val vault = CredentialVault(db)
        repository.saveProfile(profile(id = "profile-1", hostId = "host-1"))
        repository.saveProfile(profile(id = "host-1", hostId = "host-1", name = "Legacy id-keyed profile"))
        db.hostsQueries.upsert(
            id = "host-1",
            display_name = "Office Mac",
            platform = "MACOS",
            online = 0L,
            last_seen = null,
            capabilities_json = "{}",
        )
        vault.saveVncPassword("host-1", "Office Mac", "vnc-pass")
        vault.saveSshPassword("host-1", "Office Mac", "ssh-pass")
        vault.saveSunshineIdentity("host-1", "Omarchy", "{\"key\":\"private\"}")
        repository.saveProfile(profile(id = "host-2", hostId = "host-2", name = "Laptop"))
        vault.saveVncPassword("host-2", "Laptop", "vnc-pass-2")

        repository.deleteMachineCascade("host-1")

        assertTrue(repository.getProfiles().all { it.hostId != "host-1" && it.id != "host-1" })
        assertNull(db.hostsQueries.selectById("host-1").executeAsOneOrNull())
        assertNull(db.credentialsQueries.selectByHostId("host-1").executeAsOneOrNull())
        assertNull(db.credentialsQueries.selectByHostId("host-1#ssh").executeAsOneOrNull())
        assertNull(db.credentialsQueries.selectByHostId("host-1#sunshine").executeAsOneOrNull())
        assertEquals("vnc-pass-2", vault.password("host-2"))
    }

    @Test
    fun deleteMachineCascadeAlsoRemovesCorruptProfileRows() = runBlocking {
        val db = newDatabase()
        db.connectionProfilesQueries.upsertProfile(
            id = "host-1",
            name = "Corrupt",
            host_id = "host-1",
            profile_json = "{not-json",
            updated_at = "2024-01-01T00:00:00Z",
        )

        SqlDelightSessionRepository(db).deleteMachineCascade("host-1")

        assertNull(db.connectionProfilesQueries.selectProfileById("host-1").executeAsOneOrNull())
        assertNull(db.connectionProfilesQueries.selectProfileByHostId("host-1").executeAsOneOrNull())
    }
}
