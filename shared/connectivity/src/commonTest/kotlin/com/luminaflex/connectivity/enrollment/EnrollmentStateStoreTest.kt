package com.luminaflex.connectivity.enrollment

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

class EnrollmentStateStoreTest {
    @Test
    fun saveAndReloadRoundTripsTheVersionedSnapshot() = runBlocking {
        val storage = MemoryEnrollmentStateStorage()
        val snapshot = snapshot()

        PersistentEnrollmentStateStore(storage).save(snapshot)

        val reloaded = PersistentEnrollmentStateStore(storage).load()
        assertEquals(snapshot, reloaded)
    }

    @Test
    fun reloadedSnapshotCanRestoreAFreshLifecycle() = runBlocking {
        val store = PersistentEnrollmentStateStore(MemoryEnrollmentStateStorage())
        store.save(snapshot())
        val restored = EnrollmentLifecycle({ 150L }) { _, _ -> EnrollmentProofResult.VERIFIED }

        assertIs<EnrollmentResult.Accepted<Unit>>(restored.restore(store.load()!!))
        assertEquals(EnrollmentInvitationStatus.ISSUED, restored.invitationStatus("invite-1"))
    }

    @Test
    fun validRecoveryDocumentReplacesCorruptPrimary() = runBlocking {
        val storage = MemoryEnrollmentStateStorage()
        val snapshot = snapshot()
        val writer = PersistentEnrollmentStateStore(storage)
        writer.save(snapshot)
        val committed = storage.primary

        storage.primary = "{not-json"
        storage.recovery = committed

        assertEquals(snapshot, PersistentEnrollmentStateStore(storage).load())
        assertEquals(committed, storage.primary)
        assertNull(storage.recovery)
    }

    @Test
    fun corruptPrimaryAndRecoveryFailClosed() = runBlocking {
        val storage = MemoryEnrollmentStateStorage().apply {
            primary = "{not-json"
            recovery = "also-not-json"
        }

        assertFailsWith<EnrollmentStatePersistenceException> {
            PersistentEnrollmentStateStore(storage).load()
        }
        Unit
    }

    @Test
    fun corruptRecoveryWithoutPrimaryFailsClosed() = runBlocking {
        val storage = MemoryEnrollmentStateStorage().apply {
            recovery = "also-not-json"
        }

        assertFailsWith<EnrollmentStatePersistenceException> {
            PersistentEnrollmentStateStore(storage).load()
        }
        Unit
    }

    private fun snapshot() = EnrollmentStateSnapshot(
        scopes = listOf(
            EnrollmentScopeRecord(
                scopeId = "view",
                permissions = setOf(EnrollmentPermission.VIEW),
            ),
        ),
        invitations = listOf(
            EnrollmentInvitationSnapshot(
                invitation = EnrollmentInvitation(
                    invitationId = "invite-1",
                    hostId = "host-1",
                    scopeId = "view",
                    issuedAtEpochMs = 100L,
                    expiresAtEpochMs = 200L,
                    opaquePayload = "opaque-presentation",
                ),
                status = EnrollmentInvitationStatus.ISSUED,
            ),
        ),
    )
}

private class MemoryEnrollmentStateStorage : EnrollmentStateStorage {
    var primary: String? = null
    var recovery: String? = null

    override suspend fun read(): String? = primary

    override suspend fun readRecovery(): String? = recovery

    override suspend fun writeAtomic(content: String) {
        recovery = content
        primary = recovery
        recovery = null
    }
}
