package com.luminaflex.connectivity.enrollment

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable

/**
 * Bounds for the local enrollment contract.
 *
 * These limits deliberately apply before any verifier is called. They keep
 * malformed or unexpectedly large values from becoming an unbounded local
 * state problem, without making assumptions about a future wire encoding.
 */
object EnrollmentLimits {
    const val MAX_IDENTIFIER_LENGTH = 128
    const val MAX_DISPLAY_NAME_LENGTH = 128
    const val MAX_PUBLIC_KEY_LENGTH = 8_192
    const val MAX_OPAQUE_VALUE_LENGTH = 16_384
    const val MAX_PERMISSIONS = 8
    const val MAX_ACTIVE_INVITATIONS = 64
    const val MAX_INVITATION_TTL_MILLIS = 15 * 60 * 1_000L
    const val MAX_SNAPSHOT_RECORDS = 4_096
}

object EnrollmentSnapshotVersions {
    const val CURRENT = 1
}

@Serializable
enum class EnrollmentInvitationStatus {
    ISSUED,
    CONSUMED,
    EXPIRED,
    REVOKED,
}

@Serializable
enum class EnrollmentDeviceStatus {
    ACTIVE,
    REVOKED,
}

@Serializable
enum class EnrollmentPermission {
    VIEW,
    INPUT,
    CLIPBOARD,
    FILE_TRANSFER,
}

/** Stable, non-sensitive result codes for callers and UI. */
@Serializable
enum class EnrollmentErrorCode(val safeMessage: String) {
    INVALID_INVITATION("The invitation is invalid."),
    INVITATION_NOT_FOUND("The invitation is no longer available."),
    INVITATION_EXPIRED("The invitation has expired."),
    INVITATION_REVOKED("The invitation has been revoked."),
    INVITATION_ALREADY_CONSUMED("The invitation has already been used."),
    INVITATION_CAPACITY_REACHED("Too many invitations are active."),
    INVALID_SCOPE("The access scope is invalid."),
    SCOPE_NOT_FOUND("The requested access scope is unavailable."),
    SCOPE_ALREADY_EXISTS("The access scope already exists."),
    SCOPE_MISMATCH("The invitation does not grant the requested scope."),
    INVALID_DEVICE_IDENTITY("The device identity is invalid."),
    DEVICE_ALREADY_ENROLLED("The device is already enrolled for this scope."),
    ENROLLMENT_NOT_FOUND("The device enrollment is no longer available."),
    ENROLLMENT_REVOKED("The device enrollment has been revoked."),
    INVALID_SNAPSHOT("The enrollment recovery state is invalid."),
    SNAPSHOT_VERSION_UNSUPPORTED("The enrollment recovery state is unsupported."),
    PERSISTENCE_UNAVAILABLE("The enrollment state could not be persisted."),
    PROOF_INVALID("The enrollment proof could not be accepted."),
    PROOF_UNAVAILABLE("Enrollment verification is temporarily unavailable."),
}

@Serializable
data class EnrollmentError(
    val code: EnrollmentErrorCode,
    val status: EnrollmentInvitationStatus? = null,
) {
    /** A fixed message; identifiers, proofs, and verifier details never escape. */
    val safeMessage: String get() = code.safeMessage
}

/** Identity material is opaque to this contract; cryptographic use belongs to the verifier. */
@Serializable
data class EnrollmentDeviceIdentity(
    val deviceId: String,
    val keyId: String,
    val publicKey: String,
    val displayName: String,
)

@Serializable
data class EnrollmentScopeRecord(
    val scopeId: String,
    val permissions: Set<EnrollmentPermission>,
)

/**
 * An invitation carries opaque presentation material only. This module does not
 * generate, sign, hash, or otherwise interpret it.
 */
@Serializable
data class EnrollmentInvitation(
    val invitationId: String,
    val hostId: String,
    val scopeId: String,
    val issuedAtEpochMs: Long,
    val expiresAtEpochMs: Long,
    val opaquePayload: String,
)

@Serializable
data class EnrollmentRequest(
    val invitationId: String,
    val requestedScopeId: String,
    val device: EnrollmentDeviceIdentity,
    val proof: String,
)

@Serializable
data class EnrollmentDeviceRecord(
    val identity: EnrollmentDeviceIdentity,
    val scope: EnrollmentScopeRecord,
    val enrolledAtEpochMs: Long,
    val status: EnrollmentDeviceStatus = EnrollmentDeviceStatus.ACTIVE,
    /** Empty only for pre-snapshot callers; restore rejects records without provenance. */
    val invitationId: String = "",
)

@Serializable
data class EnrollmentInvitationSnapshot(
    val invitation: EnrollmentInvitation,
    val status: EnrollmentInvitationStatus,
)

/**
 * Versioned recovery boundary for the lifecycle state.
 *
 * Persistence is deliberately outside this module. A persistence adapter can
 * serialize this value, write it atomically, and restore it after a restart;
 * [EnrollmentLifecycle.restore] validates the complete graph before changing
 * live state.
 */
@Serializable
data class EnrollmentStateSnapshot(
    val schemaVersion: Int = EnrollmentSnapshotVersions.CURRENT,
    val scopes: List<EnrollmentScopeRecord> = emptyList(),
    val invitations: List<EnrollmentInvitationSnapshot> = emptyList(),
    val enrollments: List<EnrollmentDeviceRecord> = emptyList(),
)

@Serializable
enum class EnrollmentProofResult {
    VERIFIED,
    REJECTED,
    UNAVAILABLE,
}

/**
 * Cryptographic verification boundary for enrollment.
 *
 * Implementations may use a reviewed platform or protocol verifier. The
 * lifecycle never treats an opaque proof as valid by itself and never exposes
 * verifier exceptions or material in its public errors.
 */
fun interface EnrollmentProofValidator {
    fun verify(invitation: EnrollmentInvitation, request: EnrollmentRequest): EnrollmentProofResult
}

sealed interface EnrollmentResult<out T> {
    data class Accepted<T>(val value: T) : EnrollmentResult<T>

    data class Rejected(val error: EnrollmentError) : EnrollmentResult<Nothing>
}

/**
 * Local, in-memory LF-17/LF-18 enrollment state machine.
 *
 * It intentionally has no transport, persistence, or handshake behavior. A
 * host can supply invitation presentation material and an injected verifier;
 * this class only validates bounds and owns deterministic lifecycle transitions.
 */
class EnrollmentLifecycle(
    private val nowEpochMs: () -> Long,
    private val proofValidator: EnrollmentProofValidator,
) {
    private data class InvitationState(
        val invitation: EnrollmentInvitation,
        var status: EnrollmentInvitationStatus,
    )

    private data class EnrollmentKey(val deviceId: String, val scopeId: String)

    private val scopes = linkedMapOf<String, EnrollmentScopeRecord>()
    private val invitations = linkedMapOf<String, InvitationState>()
    private val enrollments = linkedMapOf<EnrollmentKey, EnrollmentDeviceRecord>()

    fun registerScope(scope: EnrollmentScopeRecord): EnrollmentResult<EnrollmentScopeRecord> {
        validateScope(scope)?.let { return EnrollmentResult.Rejected(it) }
        if (scopes.containsKey(scope.scopeId)) {
            return EnrollmentResult.Rejected(
                EnrollmentError(EnrollmentErrorCode.SCOPE_ALREADY_EXISTS),
            )
        }
        scopes[scope.scopeId] = scope
        return EnrollmentResult.Accepted(scope)
    }

    /**
     * Registers an invitation prepared by an issuer. The issuer remains
     * responsible for producing opaque presentation material and proof inputs.
     */
    fun issueInvitation(invitation: EnrollmentInvitation): EnrollmentResult<EnrollmentInvitation> {
        validateInvitation(invitation)?.let { return EnrollmentResult.Rejected(it) }
        val now = nowEpochMs()
        if (invitation.issuedAtEpochMs > now || invitation.expiresAtEpochMs <= now) {
            return EnrollmentResult.Rejected(
                EnrollmentError(EnrollmentErrorCode.INVALID_INVITATION),
            )
        }
        if (!scopes.containsKey(invitation.scopeId)) {
            return EnrollmentResult.Rejected(
                EnrollmentError(EnrollmentErrorCode.SCOPE_NOT_FOUND),
            )
        }
        expireInvitationsAt(now)
        if (invitations.values.count { it.status == EnrollmentInvitationStatus.ISSUED } >=
            EnrollmentLimits.MAX_ACTIVE_INVITATIONS
        ) {
            return EnrollmentResult.Rejected(
                EnrollmentError(EnrollmentErrorCode.INVITATION_CAPACITY_REACHED),
            )
        }
        if (invitations.containsKey(invitation.invitationId)) {
            return EnrollmentResult.Rejected(
                EnrollmentError(EnrollmentErrorCode.INVALID_INVITATION),
            )
        }
        invitations[invitation.invitationId] =
            InvitationState(invitation, EnrollmentInvitationStatus.ISSUED)
        return EnrollmentResult.Accepted(invitation)
    }

    fun consume(request: EnrollmentRequest): EnrollmentResult<EnrollmentDeviceRecord> {
        validateRequest(request)?.let { return EnrollmentResult.Rejected(it) }

        val state = invitations[request.invitationId]
            ?: return EnrollmentResult.Rejected(
                EnrollmentError(EnrollmentErrorCode.INVITATION_NOT_FOUND),
            )
        when (state.status) {
            EnrollmentInvitationStatus.CONSUMED ->
                return EnrollmentResult.Rejected(
                    EnrollmentError(
                        EnrollmentErrorCode.INVITATION_ALREADY_CONSUMED,
                        EnrollmentInvitationStatus.CONSUMED,
                    ),
                )
            EnrollmentInvitationStatus.EXPIRED ->
                return EnrollmentResult.Rejected(
                    EnrollmentError(
                        EnrollmentErrorCode.INVITATION_EXPIRED,
                        EnrollmentInvitationStatus.EXPIRED,
                    ),
                )
            EnrollmentInvitationStatus.REVOKED ->
                return EnrollmentResult.Rejected(
                    EnrollmentError(
                        EnrollmentErrorCode.INVITATION_REVOKED,
                        EnrollmentInvitationStatus.REVOKED,
                    ),
                )
            EnrollmentInvitationStatus.ISSUED -> Unit
        }

        val now = nowEpochMs()
        if (now >= state.invitation.expiresAtEpochMs) {
            state.status = EnrollmentInvitationStatus.EXPIRED
            return EnrollmentResult.Rejected(
                EnrollmentError(
                    EnrollmentErrorCode.INVITATION_EXPIRED,
                    EnrollmentInvitationStatus.EXPIRED,
                ),
            )
        }
        if (request.requestedScopeId != state.invitation.scopeId) {
            return EnrollmentResult.Rejected(
                EnrollmentError(EnrollmentErrorCode.SCOPE_MISMATCH),
            )
        }
        val scope = scopes[state.invitation.scopeId]
            ?: return EnrollmentResult.Rejected(
                EnrollmentError(EnrollmentErrorCode.SCOPE_NOT_FOUND),
            )
        val key = EnrollmentKey(request.device.deviceId, scope.scopeId)
        if (enrollments.containsKey(key)) {
            return EnrollmentResult.Rejected(
                EnrollmentError(EnrollmentErrorCode.DEVICE_ALREADY_ENROLLED),
            )
        }

        val verification = try {
            proofValidator.verify(state.invitation, request)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            EnrollmentProofResult.UNAVAILABLE
        }
        when (verification) {
            EnrollmentProofResult.REJECTED ->
                return EnrollmentResult.Rejected(EnrollmentError(EnrollmentErrorCode.PROOF_INVALID))
            EnrollmentProofResult.UNAVAILABLE ->
                return EnrollmentResult.Rejected(EnrollmentError(EnrollmentErrorCode.PROOF_UNAVAILABLE))
            EnrollmentProofResult.VERIFIED -> Unit
        }

        val record = EnrollmentDeviceRecord(
            identity = request.device,
            scope = scope,
            invitationId = state.invitation.invitationId,
            enrolledAtEpochMs = now,
        )
        state.status = EnrollmentInvitationStatus.CONSUMED
        enrollments[key] = record
        return EnrollmentResult.Accepted(record)
    }

    fun revokeInvitation(invitationId: String): EnrollmentResult<Unit> {
        if (!isIdentifier(invitationId)) {
            return EnrollmentResult.Rejected(
                EnrollmentError(EnrollmentErrorCode.INVALID_INVITATION),
            )
        }
        val state = invitations[invitationId]
            ?: return EnrollmentResult.Rejected(
                EnrollmentError(EnrollmentErrorCode.INVITATION_NOT_FOUND),
            )
        when (state.status) {
            EnrollmentInvitationStatus.ISSUED -> {
                state.status = EnrollmentInvitationStatus.REVOKED
                return EnrollmentResult.Accepted(Unit)
            }
            EnrollmentInvitationStatus.REVOKED ->
                return EnrollmentResult.Rejected(
                    EnrollmentError(
                        EnrollmentErrorCode.INVITATION_REVOKED,
                        EnrollmentInvitationStatus.REVOKED,
                    ),
                )
            EnrollmentInvitationStatus.EXPIRED ->
                return EnrollmentResult.Rejected(
                    EnrollmentError(
                        EnrollmentErrorCode.INVITATION_EXPIRED,
                        EnrollmentInvitationStatus.EXPIRED,
                    ),
                )
            EnrollmentInvitationStatus.CONSUMED ->
                return EnrollmentResult.Rejected(
                    EnrollmentError(
                        EnrollmentErrorCode.INVITATION_ALREADY_CONSUMED,
                        EnrollmentInvitationStatus.CONSUMED,
                    ),
                )
        }
    }

    fun revokeEnrollment(deviceId: String, scopeId: String): EnrollmentResult<EnrollmentDeviceRecord> {
        if (!isIdentifier(deviceId) || !isIdentifier(scopeId)) {
            return EnrollmentResult.Rejected(
                EnrollmentError(EnrollmentErrorCode.INVALID_DEVICE_IDENTITY),
            )
        }
        val key = EnrollmentKey(deviceId, scopeId)
        val record = enrollments[key]
            ?: return EnrollmentResult.Rejected(
                EnrollmentError(EnrollmentErrorCode.ENROLLMENT_NOT_FOUND),
            )
        if (record.status == EnrollmentDeviceStatus.REVOKED) {
            return EnrollmentResult.Rejected(EnrollmentError(EnrollmentErrorCode.ENROLLMENT_REVOKED))
        }
        val revoked = record.copy(status = EnrollmentDeviceStatus.REVOKED)
        enrollments[key] = revoked
        return EnrollmentResult.Accepted(revoked)
    }

    /** Marks all invitations whose deadline has passed and returns the count changed. */
    fun expireInvitations(): Int = expireInvitationsAt(nowEpochMs())

    fun snapshot(): EnrollmentStateSnapshot = EnrollmentStateSnapshot(
        scopes = scopes.values.toList(),
        invitations = invitations.values.map { state ->
            EnrollmentInvitationSnapshot(state.invitation, state.status)
        },
        enrollments = enrollments.values.toList(),
    )

    /**
     * Restores a previously captured state atomically. Expired issued
     * invitations are reconciled during restore; every other invalid or
     * inconsistent record rejects the whole snapshot without mutation.
     */
    fun restore(snapshot: EnrollmentStateSnapshot): EnrollmentResult<Unit> {
        return restoreInternal(snapshot, reconcileExpiredInvitations = true)
    }

    /**
     * Restores a snapshot without applying time-based reconciliation.
     *
     * This is intentionally internal: the coordinator uses it only to return
     * the in-memory lifecycle to the exact state it had before a failed save.
     */
    internal fun restoreExact(snapshot: EnrollmentStateSnapshot): EnrollmentResult<Unit> =
        restoreInternal(snapshot, reconcileExpiredInvitations = false)

    private fun restoreInternal(
        snapshot: EnrollmentStateSnapshot,
        reconcileExpiredInvitations: Boolean,
    ): EnrollmentResult<Unit> {
        if (snapshot.schemaVersion != EnrollmentSnapshotVersions.CURRENT) {
            return EnrollmentResult.Rejected(
                EnrollmentError(EnrollmentErrorCode.SNAPSHOT_VERSION_UNSUPPORTED),
            )
        }
        if (snapshot.scopes.size > EnrollmentLimits.MAX_SNAPSHOT_RECORDS ||
            snapshot.invitations.size > EnrollmentLimits.MAX_SNAPSHOT_RECORDS ||
            snapshot.enrollments.size > EnrollmentLimits.MAX_SNAPSHOT_RECORDS
        ) {
            return EnrollmentResult.Rejected(EnrollmentError(EnrollmentErrorCode.INVALID_SNAPSHOT))
        }

        val now = nowEpochMs()
        val restoredScopes = linkedMapOf<String, EnrollmentScopeRecord>()
        for (scope in snapshot.scopes) {
            if (validateScope(scope) != null || restoredScopes.put(scope.scopeId, scope) != null) {
                return EnrollmentResult.Rejected(EnrollmentError(EnrollmentErrorCode.INVALID_SNAPSHOT))
            }
        }

        val restoredInvitations = linkedMapOf<String, InvitationState>()
        for (entry in snapshot.invitations) {
            val invitation = entry.invitation
            if (validateInvitation(invitation) != null ||
                invitation.issuedAtEpochMs > now ||
                !restoredScopes.containsKey(invitation.scopeId) ||
                restoredInvitations.containsKey(invitation.invitationId)
            ) {
                return EnrollmentResult.Rejected(EnrollmentError(EnrollmentErrorCode.INVALID_SNAPSHOT))
            }
            val status = if (reconcileExpiredInvitations &&
                entry.status == EnrollmentInvitationStatus.ISSUED &&
                now >= invitation.expiresAtEpochMs
            ) {
                EnrollmentInvitationStatus.EXPIRED
            } else {
                entry.status
            }
            restoredInvitations[invitation.invitationId] = InvitationState(invitation, status)
        }

        if (restoredInvitations.values.count { it.status == EnrollmentInvitationStatus.ISSUED } >
            EnrollmentLimits.MAX_ACTIVE_INVITATIONS
        ) {
            return EnrollmentResult.Rejected(EnrollmentError(EnrollmentErrorCode.INVALID_SNAPSHOT))
        }

        val enrollmentCountsByInvitation = mutableMapOf<String, Int>()
        val restoredEnrollments = linkedMapOf<EnrollmentKey, EnrollmentDeviceRecord>()
        for (record in snapshot.enrollments) {
            val identityError = validateDevice(record.identity)
            val invitation = restoredInvitations[record.invitationId]
            val scope = restoredScopes[record.scope.scopeId]
            val key = EnrollmentKey(record.identity.deviceId, record.scope.scopeId)
            if (identityError != null ||
                !isIdentifier(record.invitationId) ||
                record.enrolledAtEpochMs < 0L ||
                scope == null ||
                record.scope != scope ||
                invitation == null ||
                invitation.invitation.scopeId != record.scope.scopeId ||
                invitation.status != EnrollmentInvitationStatus.CONSUMED ||
                restoredEnrollments.put(key, record) != null
            ) {
                return EnrollmentResult.Rejected(EnrollmentError(EnrollmentErrorCode.INVALID_SNAPSHOT))
            }
            enrollmentCountsByInvitation[record.invitationId] =
                (enrollmentCountsByInvitation[record.invitationId] ?: 0) + 1
        }

        if (restoredInvitations.values.any { state ->
                state.status == EnrollmentInvitationStatus.CONSUMED &&
                    enrollmentCountsByInvitation[state.invitation.invitationId] != 1
            }
        ) {
            return EnrollmentResult.Rejected(EnrollmentError(EnrollmentErrorCode.INVALID_SNAPSHOT))
        }

        scopes.clear()
        scopes.putAll(restoredScopes)
        invitations.clear()
        invitations.putAll(restoredInvitations)
        enrollments.clear()
        enrollments.putAll(restoredEnrollments)
        return EnrollmentResult.Accepted(Unit)
    }

    fun invitationStatus(invitationId: String): EnrollmentInvitationStatus? =
        invitations[invitationId]?.status

    fun enrollmentStatus(deviceId: String, scopeId: String): EnrollmentDeviceStatus? =
        enrollments[EnrollmentKey(deviceId, scopeId)]?.status

    private fun expireInvitationsAt(now: Long): Int {
        var expired = 0
        invitations.values.forEach { state ->
            if (state.status == EnrollmentInvitationStatus.ISSUED &&
                now >= state.invitation.expiresAtEpochMs
            ) {
                state.status = EnrollmentInvitationStatus.EXPIRED
                expired += 1
            }
        }
        return expired
    }

    private fun validateScope(scope: EnrollmentScopeRecord): EnrollmentError? {
        if (!isIdentifier(scope.scopeId) ||
            scope.permissions.isEmpty() ||
            scope.permissions.size > EnrollmentLimits.MAX_PERMISSIONS
        ) {
            return EnrollmentError(EnrollmentErrorCode.INVALID_SCOPE)
        }
        return null
    }

    private fun validateInvitation(invitation: EnrollmentInvitation): EnrollmentError? {
        if (!isIdentifier(invitation.invitationId) ||
            !isIdentifier(invitation.hostId) ||
            !isIdentifier(invitation.scopeId) ||
            invitation.issuedAtEpochMs < 0L ||
            invitation.expiresAtEpochMs <= invitation.issuedAtEpochMs ||
            invitation.expiresAtEpochMs - invitation.issuedAtEpochMs > EnrollmentLimits.MAX_INVITATION_TTL_MILLIS ||
            !isOpaque(invitation.opaquePayload)
        ) {
            return EnrollmentError(EnrollmentErrorCode.INVALID_INVITATION)
        }
        return null
    }

    private fun validateRequest(request: EnrollmentRequest): EnrollmentError? {
        if (!isIdentifier(request.invitationId) || !isIdentifier(request.requestedScopeId)) {
            return EnrollmentError(EnrollmentErrorCode.INVALID_INVITATION)
        }
        if (validateDevice(request.device) != null) {
            return EnrollmentError(EnrollmentErrorCode.INVALID_DEVICE_IDENTITY)
        }
        if (!isOpaque(request.proof)) {
            return EnrollmentError(EnrollmentErrorCode.PROOF_INVALID)
        }
        return null
    }

    private fun validateDevice(device: EnrollmentDeviceIdentity): EnrollmentError? {
        if (!isIdentifier(device.deviceId) ||
            !isIdentifier(device.keyId) ||
            !isOpaque(device.publicKey, EnrollmentLimits.MAX_PUBLIC_KEY_LENGTH) ||
            !isDisplayName(device.displayName)
        ) {
            return EnrollmentError(EnrollmentErrorCode.INVALID_DEVICE_IDENTITY)
        }
        return null
    }

    private fun isIdentifier(value: String): Boolean =
        value.length in 1..EnrollmentLimits.MAX_IDENTIFIER_LENGTH &&
            value.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' || it == ':' }

    private fun isDisplayName(value: String): Boolean =
        value.trim().isNotEmpty() &&
            value.length <= EnrollmentLimits.MAX_DISPLAY_NAME_LENGTH &&
            value.none { it.isISOControl() }

    private fun isOpaque(value: String, maxLength: Int = EnrollmentLimits.MAX_OPAQUE_VALUE_LENGTH): Boolean =
        value.length in 1..maxLength && value.none { it.isISOControl() || it.isWhitespace() }
}
