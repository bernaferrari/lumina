package com.luminaflex.connectivity.enrollment

import kotlinx.coroutines.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EnrollmentLifecycleTest {
    private var now = 1_000L
    private var verificationCalls = 0

    private val verifier = EnrollmentProofValidator { _, request ->
        verificationCalls += 1
        when (request.proof) {
            "valid-proof" -> EnrollmentProofResult.VERIFIED
            "unavailable" -> EnrollmentProofResult.UNAVAILABLE
            else -> EnrollmentProofResult.REJECTED
        }
    }

    private fun lifecycle(): EnrollmentLifecycle = EnrollmentLifecycle({ now }, verifier)

    private fun scope(id: String = "scope-view") = EnrollmentScopeRecord(
        scopeId = id,
        permissions = setOf(EnrollmentPermission.VIEW),
    )

    private fun invitation(
        id: String = "invite-1",
        scopeId: String = "scope-view",
        expiresAt: Long = now + 10_000L,
    ) = EnrollmentInvitation(
        invitationId = id,
        hostId = "host-1",
        scopeId = scopeId,
        issuedAtEpochMs = now,
        expiresAtEpochMs = expiresAt,
        opaquePayload = "opaque-presentation",
    )

    private fun request(
        invitationId: String = "invite-1",
        requestedScopeId: String = "scope-view",
        deviceId: String = "device-1",
        proof: String = "valid-proof",
    ) = EnrollmentRequest(
        invitationId = invitationId,
        requestedScopeId = requestedScopeId,
        device = EnrollmentDeviceIdentity(
            deviceId = deviceId,
            keyId = "key-1",
            publicKey = "opaque-public-key",
            displayName = "Viewer",
        ),
        proof = proof,
    )

    private fun EnrollmentLifecycle.withDefaultScope(): EnrollmentLifecycle {
        assertIs<EnrollmentResult.Accepted<EnrollmentScopeRecord>>(registerScope(scope()))
        return this
    }

    @Test
    fun expiredInvitationCannotBeConsumedAndIsMarkedExpired() {
        val lifecycle = lifecycle().withDefaultScope()
        assertIs<EnrollmentResult.Accepted<EnrollmentInvitation>>(lifecycle.issueInvitation(invitation()))

        now += 10_000L
        val result = lifecycle.consume(request())

        val rejected = assertIs<EnrollmentResult.Rejected>(result)
        assertEquals(EnrollmentErrorCode.INVITATION_EXPIRED, rejected.error.code)
        assertEquals(EnrollmentInvitationStatus.EXPIRED, lifecycle.invitationStatus("invite-1"))
        assertEquals(0, verificationCalls)
    }

    @Test
    fun successfulConsumptionIsSingleUseAndReplayIsRejected() {
        val lifecycle = lifecycle().withDefaultScope()
        lifecycle.issueInvitation(invitation())

        val first = assertIs<EnrollmentResult.Accepted<EnrollmentDeviceRecord>>(lifecycle.consume(request()))
        assertEquals(EnrollmentDeviceStatus.ACTIVE, first.value.status)
        val replay = assertIs<EnrollmentResult.Rejected>(lifecycle.consume(request(deviceId = "device-2")))

        assertEquals(EnrollmentErrorCode.INVITATION_ALREADY_CONSUMED, replay.error.code)
        assertEquals(EnrollmentInvitationStatus.CONSUMED, lifecycle.invitationStatus("invite-1"))
        assertEquals(1, verificationCalls)
    }

    @Test
    fun revokedInvitationCannotBeConsumed() {
        val lifecycle = lifecycle().withDefaultScope()
        lifecycle.issueInvitation(invitation())
        assertIs<EnrollmentResult.Accepted<Unit>>(lifecycle.revokeInvitation("invite-1"))

        val result = assertIs<EnrollmentResult.Rejected>(lifecycle.consume(request()))

        assertEquals(EnrollmentErrorCode.INVITATION_REVOKED, result.error.code)
        assertEquals(EnrollmentInvitationStatus.REVOKED, lifecycle.invitationStatus("invite-1"))
        assertEquals(0, verificationCalls)
    }

    @Test
    fun requestedScopeCannotCrossInvitationScope() {
        val lifecycle = lifecycle()
        lifecycle.registerScope(scope("scope-view"))
        lifecycle.registerScope(scope("scope-control"))
        lifecycle.issueInvitation(invitation(scopeId = "scope-view"))

        val result = assertIs<EnrollmentResult.Rejected>(
            lifecycle.consume(request(requestedScopeId = "scope-control")),
        )

        assertEquals(EnrollmentErrorCode.SCOPE_MISMATCH, result.error.code)
        assertEquals(EnrollmentInvitationStatus.ISSUED, lifecycle.invitationStatus("invite-1"))
        assertEquals(0, verificationCalls)
    }

    @Test
    fun malformedInputsAreBoundedAndDoNotLeakSensitiveValues() {
        val lifecycle = lifecycle()
        val malformed = invitation(id = "bad id")
        val result = assertIs<EnrollmentResult.Rejected>(lifecycle.issueInvitation(malformed))

        assertEquals(EnrollmentErrorCode.INVALID_INVITATION, result.error.code)
        assertFalse(result.error.safeMessage.contains("bad id"))
        assertFalse(result.error.safeMessage.contains("opaque"))

        lifecycle.registerScope(scope())
        val malformedRequest = request(proof = "\u0000secret-proof")
        val requestResult = assertIs<EnrollmentResult.Rejected>(lifecycle.consume(malformedRequest))
        assertEquals(EnrollmentErrorCode.PROOF_INVALID, requestResult.error.code)
        assertEquals(0, verificationCalls)
    }

    @Test
    fun verifierRejectionAndTemporaryFailureDoNotConsumeInvitation() {
        val lifecycle = lifecycle().withDefaultScope()
        lifecycle.issueInvitation(invitation())

        val invalid = assertIs<EnrollmentResult.Rejected>(lifecycle.consume(request(proof = "wrong")))
        assertEquals(EnrollmentErrorCode.PROOF_INVALID, invalid.error.code)
        assertEquals(EnrollmentInvitationStatus.ISSUED, lifecycle.invitationStatus("invite-1"))

        val unavailable = assertIs<EnrollmentResult.Rejected>(lifecycle.consume(request(proof = "unavailable")))
        assertEquals(EnrollmentErrorCode.PROOF_UNAVAILABLE, unavailable.error.code)
        assertEquals(EnrollmentInvitationStatus.ISSUED, lifecycle.invitationStatus("invite-1"))
    }

    @Test
    fun verifierCancellationIsPropagatedAndDoesNotConsumeInvitation() {
        val lifecycle = EnrollmentLifecycle({ now }) { _, _ ->
            throw CancellationException("verification cancelled")
        }.withDefaultScope()
        lifecycle.issueInvitation(invitation())

        assertFailsWith<CancellationException> {
            lifecycle.consume(request())
        }

        assertEquals(EnrollmentInvitationStatus.ISSUED, lifecycle.invitationStatus("invite-1"))
        assertEquals(null, lifecycle.enrollmentStatus("device-1", "scope-view"))
    }

    @Test
    fun enrolledDeviceCanBeRevokedWithoutRevokingAnotherScope() {
        val lifecycle = lifecycle()
        lifecycle.registerScope(scope("scope-view"))
        lifecycle.registerScope(scope("scope-control"))
        lifecycle.issueInvitation(invitation(scopeId = "scope-view"))
        lifecycle.issueInvitation(invitation(id = "invite-2", scopeId = "scope-control"))
        lifecycle.consume(request())
        lifecycle.consume(request(invitationId = "invite-2", requestedScopeId = "scope-control"))

        val revoked = assertIs<EnrollmentResult.Accepted<EnrollmentDeviceRecord>>(
            lifecycle.revokeEnrollment("device-1", "scope-view"),
        )

        assertEquals(EnrollmentDeviceStatus.REVOKED, revoked.value.status)
        assertEquals(EnrollmentDeviceStatus.REVOKED, lifecycle.enrollmentStatus("device-1", "scope-view"))
        assertEquals(EnrollmentDeviceStatus.ACTIVE, lifecycle.enrollmentStatus("device-1", "scope-control"))
    }

    @Test
    fun expireInvitationsOnlyChangesPastIssuedInvitations() {
        val lifecycle = lifecycle().withDefaultScope()
        lifecycle.issueInvitation(invitation(id = "past", expiresAt = now + 1_000L))
        lifecycle.issueInvitation(invitation(id = "future", expiresAt = now + 5_000L))

        now += 1_000L
        assertEquals(1, lifecycle.expireInvitations())
        assertEquals(EnrollmentInvitationStatus.EXPIRED, lifecycle.invitationStatus("past"))
        assertEquals(EnrollmentInvitationStatus.ISSUED, lifecycle.invitationStatus("future"))
    }

    @Test
    fun safeErrorsExposeStableCodesOnly() {
        val lifecycle = lifecycle()
        val result = assertIs<EnrollmentResult.Rejected>(lifecycle.revokeInvitation("missing"))

        assertEquals(EnrollmentErrorCode.INVITATION_NOT_FOUND, result.error.code)
        assertNotNull(result.error.safeMessage)
        assertTrue(result.error.safeMessage.length < 100)
    }

    @Test
    fun snapshotRestorePreservesSingleUseAndRevocationState() {
        val original = lifecycle().withDefaultScope()
        original.issueInvitation(invitation())
        original.consume(request())
        original.revokeEnrollment("device-1", "scope-view")
        val snapshot = original.snapshot()

        val restored = lifecycle()
        assertIs<EnrollmentResult.Accepted<Unit>>(restored.restore(snapshot))

        assertEquals(EnrollmentInvitationStatus.CONSUMED, restored.invitationStatus("invite-1"))
        assertEquals(EnrollmentDeviceStatus.REVOKED, restored.enrollmentStatus("device-1", "scope-view"))
        val replay = assertIs<EnrollmentResult.Rejected>(restored.consume(request(deviceId = "device-2")))
        assertEquals(EnrollmentErrorCode.INVITATION_ALREADY_CONSUMED, replay.error.code)
    }

    @Test
    fun invalidSnapshotDoesNotPartiallyReplaceLiveState() {
        val lifecycle = lifecycle().withDefaultScope()
        lifecycle.issueInvitation(invitation())
        val invalid = EnrollmentStateSnapshot(
            scopes = listOf(scope()),
            invitations = listOf(
                EnrollmentInvitationSnapshot(
                    invitation = invitation(id = "replacement"),
                    status = EnrollmentInvitationStatus.CONSUMED,
                ),
            ),
        )

        val result = assertIs<EnrollmentResult.Rejected>(lifecycle.restore(invalid))

        assertEquals(EnrollmentErrorCode.INVALID_SNAPSHOT, result.error.code)
        assertEquals(EnrollmentInvitationStatus.ISSUED, lifecycle.invitationStatus("invite-1"))
        assertEquals(null, lifecycle.invitationStatus("replacement"))
    }

    @Test
    fun restoreReconcilesExpiredIssuedInvitationsBeforeTheyCanBeUsed() {
        val lifecycle = lifecycle().withDefaultScope()
        lifecycle.issueInvitation(invitation())
        val snapshot = lifecycle.snapshot()
        now += 10_000L

        val restored = lifecycle()
        assertIs<EnrollmentResult.Accepted<Unit>>(restored.restore(snapshot))

        assertEquals(EnrollmentInvitationStatus.EXPIRED, restored.invitationStatus("invite-1"))
        val result = assertIs<EnrollmentResult.Rejected>(restored.consume(request()))
        assertEquals(EnrollmentErrorCode.INVITATION_EXPIRED, result.error.code)
    }
}
