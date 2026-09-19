package com.luminaflex.connectivity.enrollment

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class EnrollmentLifecycleCoordinatorTest {
    private var now = 1_000L

    private fun lifecycle() = EnrollmentLifecycle({ now }) { _, request ->
        if (request.proof == "valid-proof") EnrollmentProofResult.VERIFIED
        else EnrollmentProofResult.REJECTED
    }

    private fun scope(id: String = "scope-view") = EnrollmentScopeRecord(
        scopeId = id,
        permissions = setOf(EnrollmentPermission.VIEW),
    )

    private fun invitation(
        id: String = "invite-1",
        expiresAt: Long = now + 10_000L,
    ) = EnrollmentInvitation(
        invitationId = id,
        hostId = "host-1",
        scopeId = "scope-view",
        issuedAtEpochMs = now,
        expiresAtEpochMs = expiresAt,
        opaquePayload = "opaque-presentation",
    )

    private fun request(
        invitationId: String = "invite-1",
        deviceId: String = "device-1",
    ) = EnrollmentRequest(
        invitationId = invitationId,
        requestedScopeId = "scope-view",
        device = EnrollmentDeviceIdentity(
            deviceId = deviceId,
            keyId = "key-1",
            publicKey = "opaque-public-key",
            displayName = "Viewer",
        ),
        proof = "valid-proof",
    )

    @Test
    fun restoreUsesStoredStateOrStartsFreshWhenStorageIsEmpty() = runBlocking {
        val source = lifecycle()
        assertIs<EnrollmentResult.Accepted<EnrollmentScopeRecord>>(source.registerScope(scope()))
        assertIs<EnrollmentResult.Accepted<EnrollmentInvitation>>(source.issueInvitation(invitation()))
        val store = RecordingEnrollmentStateStore(source.snapshot())
        val restored = lifecycle()
        val coordinator = EnrollmentLifecycleCoordinator(restored, store)

        assertIs<EnrollmentResult.Accepted<Unit>>(coordinator.restore())
        assertEquals(EnrollmentInvitationStatus.ISSUED, coordinator.invitationStatus("invite-1"))

        val fresh = lifecycle()
        val emptyCoordinator = EnrollmentLifecycleCoordinator(fresh, RecordingEnrollmentStateStore())
        assertIs<EnrollmentResult.Accepted<Unit>>(emptyCoordinator.restore())
        assertNull(emptyCoordinator.invitationStatus("invite-1"))
        assertEquals(EnrollmentStateSnapshot(), emptyCoordinator.snapshot())
    }

    @Test
    fun acceptedMutationsAndExpirationAreSavedAutomatically() = runBlocking {
        val store = RecordingEnrollmentStateStore()
        val coordinator = EnrollmentLifecycleCoordinator(lifecycle(), store)
        assertIs<EnrollmentResult.Accepted<Unit>>(coordinator.restore())

        assertIs<EnrollmentResult.Accepted<EnrollmentScopeRecord>>(coordinator.registerScope(scope()))
        assertIs<EnrollmentResult.Accepted<EnrollmentInvitation>>(coordinator.issueInvitation(invitation()))
        assertIs<EnrollmentResult.Accepted<EnrollmentDeviceRecord>>(coordinator.consume(request()))
        assertIs<EnrollmentResult.Accepted<EnrollmentDeviceRecord>>(
            coordinator.revokeEnrollment("device-1", "scope-view"),
        )
        assertIs<EnrollmentResult.Accepted<EnrollmentInvitation>>(
            coordinator.issueInvitation(invitation(id = "invite-2")),
        )
        assertIs<EnrollmentResult.Accepted<Unit>>(coordinator.revokeInvitation("invite-2"))
        assertIs<EnrollmentResult.Accepted<EnrollmentInvitation>>(
            coordinator.issueInvitation(invitation(id = "invite-3", expiresAt = now + 1L)),
        )
        now += 1L
        assertIs<EnrollmentResult.Accepted<Int>>(coordinator.expireInvitations())

        assertEquals(8, store.saves.size)
        assertEquals(EnrollmentInvitationStatus.EXPIRED, coordinator.invitationStatus("invite-3"))
        assertEquals(coordinator.snapshot(), store.latest)
    }

    @Test
    fun failedPersistenceRollsTheLifecycleBackAndReturnsSafeError() = runBlocking {
        val store = RecordingEnrollmentStateStore().apply { failNextSave = true }
        val coordinator = EnrollmentLifecycleCoordinator(lifecycle(), store)
        assertIs<EnrollmentResult.Accepted<Unit>>(coordinator.restore())

        val failed = assertIs<EnrollmentResult.Rejected>(coordinator.registerScope(scope()))
        assertEquals(EnrollmentErrorCode.PERSISTENCE_UNAVAILABLE, failed.error.code)
        assertEquals(EnrollmentStateSnapshot(), coordinator.snapshot())

        assertIs<EnrollmentResult.Accepted<EnrollmentScopeRecord>>(coordinator.registerScope(scope()))
        assertEquals(1, store.saves.size)
    }

    @Test
    fun corruptSnapshotFailsClosedWithoutMutatingTheLifecycle() = runBlocking {
        val lifecycle = lifecycle()
        assertIs<EnrollmentResult.Accepted<EnrollmentScopeRecord>>(lifecycle.registerScope(scope()))
        val coordinator = EnrollmentLifecycleCoordinator(
            lifecycle,
            CorruptEnrollmentStateStore,
        )

        val result = assertIs<EnrollmentResult.Rejected>(coordinator.restore())

        assertEquals(EnrollmentErrorCode.INVALID_SNAPSHOT, result.error.code)
        assertEquals(scope(), coordinator.snapshot().scopes.single())
        assertNull(coordinator.invitationStatus("invite-1"))
    }

    @Test
    fun restorePersistsExpiredInvitationReconciliation() = runBlocking {
        val source = lifecycle()
        assertIs<EnrollmentResult.Accepted<EnrollmentScopeRecord>>(source.registerScope(scope()))
        assertIs<EnrollmentResult.Accepted<EnrollmentInvitation>>(
            source.issueInvitation(invitation(expiresAt = now + 1L)),
        )
        val store = RecordingEnrollmentStateStore(source.snapshot())
        now += 1L
        val coordinator = EnrollmentLifecycleCoordinator(lifecycle(), store)

        assertIs<EnrollmentResult.Accepted<Unit>>(coordinator.restore())

        assertEquals(EnrollmentInvitationStatus.EXPIRED, coordinator.invitationStatus("invite-1"))
        assertEquals(1, store.saves.size)
        assertEquals(coordinator.snapshot(), store.latest)
    }
}

private class RecordingEnrollmentStateStore(
    var latest: EnrollmentStateSnapshot? = null,
) : EnrollmentStateStore {
    val saves = mutableListOf<EnrollmentStateSnapshot>()
    var failNextSave = false

    override suspend fun load(): EnrollmentStateSnapshot? = latest

    override suspend fun save(snapshot: EnrollmentStateSnapshot) {
        if (failNextSave) {
            failNextSave = false
            throw IllegalStateException("storage unavailable")
        }
        latest = snapshot
        saves += snapshot
    }
}

private object CorruptEnrollmentStateStore : EnrollmentStateStore {
    override suspend fun load(): EnrollmentStateSnapshot? =
        throw EnrollmentStateCorruptionException("corrupt")

    override suspend fun save(snapshot: EnrollmentStateSnapshot) = Unit
}
