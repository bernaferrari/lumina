package com.luminaflex.connectivity.enrollment

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Serializes enrollment mutations with their durable snapshot writes.
 *
 * Call [restore] once during startup before exposing the lifecycle to callers.
 * An empty store becomes a fresh lifecycle. A valid restored snapshot whose
 * issued invitations were reconciled as expired is normalized back to storage.
 * Proof validation and cryptographic handling remain owned by
 * [EnrollmentLifecycle] and its injected verifier.
 */
class EnrollmentLifecycleCoordinator(
    private val lifecycle: EnrollmentLifecycle,
    private val stateStore: EnrollmentStateStore,
) {
    private val mutex = Mutex()

    /** Restores durable state atomically, or starts from an empty lifecycle. */
    suspend fun restore(): EnrollmentResult<Unit> = mutex.withLock {
        val previous = lifecycle.snapshot()
        val stored = try {
            stateStore.load()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: EnrollmentStateCorruptionException) {
            return@withLock rejected(EnrollmentErrorCode.INVALID_SNAPSHOT)
        } catch (_: Throwable) {
            return@withLock rejected(EnrollmentErrorCode.PERSISTENCE_UNAVAILABLE)
        }

        val candidate = stored ?: EnrollmentStateSnapshot()
        val restored = lifecycle.restore(candidate)
        if (restored is EnrollmentResult.Rejected) {
            return@withLock restored
        }

        val normalized = lifecycle.snapshot()
        if (stored != null && normalized != stored) {
            try {
                stateStore.save(normalized)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                rollback(previous)
                return@withLock rejected(EnrollmentErrorCode.PERSISTENCE_UNAVAILABLE)
            }
        }
        EnrollmentResult.Accepted(Unit)
    }

    suspend fun registerScope(scope: EnrollmentScopeRecord): EnrollmentResult<EnrollmentScopeRecord> =
        mutate { lifecycle.registerScope(scope) }

    suspend fun issueInvitation(invitation: EnrollmentInvitation): EnrollmentResult<EnrollmentInvitation> =
        mutate { lifecycle.issueInvitation(invitation) }

    suspend fun consume(request: EnrollmentRequest): EnrollmentResult<EnrollmentDeviceRecord> =
        mutate { lifecycle.consume(request) }

    suspend fun revokeInvitation(invitationId: String): EnrollmentResult<Unit> =
        mutate { lifecycle.revokeInvitation(invitationId) }

    suspend fun revokeEnrollment(
        deviceId: String,
        scopeId: String,
    ): EnrollmentResult<EnrollmentDeviceRecord> =
        mutate { lifecycle.revokeEnrollment(deviceId, scopeId) }

    /** Persists the mutation only when at least one invitation expires. */
    suspend fun expireInvitations(): EnrollmentResult<Int> = mutex.withLock {
        val previous = lifecycle.snapshot()
        val expired = lifecycle.expireInvitations()
        val current = lifecycle.snapshot()
        if (current != previous) {
            persistOrRollback(previous, current)?.let { return@withLock EnrollmentResult.Rejected(it) }
        }
        EnrollmentResult.Accepted(expired)
    }

    fun snapshot(): EnrollmentStateSnapshot = lifecycle.snapshot()

    fun invitationStatus(invitationId: String): EnrollmentInvitationStatus? =
        lifecycle.invitationStatus(invitationId)

    fun enrollmentStatus(deviceId: String, scopeId: String): EnrollmentDeviceStatus? =
        lifecycle.enrollmentStatus(deviceId, scopeId)

    private suspend fun <T> mutate(
        operation: () -> EnrollmentResult<T>,
    ): EnrollmentResult<T> = mutex.withLock {
        val previous = lifecycle.snapshot()
        val result = operation()
        val current = lifecycle.snapshot()

        // A rejected consume or issue can still mark old invitations expired.
        // Persist any observed state change, while accepted operations always
        // receive a durable write as part of their success contract.
        if (result is EnrollmentResult.Accepted || current != previous) {
            persistOrRollback(previous, current)?.let { return@withLock EnrollmentResult.Rejected(it) }
        }
        result
    }

    private suspend fun persistOrRollback(
        previous: EnrollmentStateSnapshot,
        current: EnrollmentStateSnapshot,
    ): EnrollmentError? {
        try {
            stateStore.save(current)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            rollback(previous)
            return EnrollmentError(EnrollmentErrorCode.PERSISTENCE_UNAVAILABLE)
        }
        return null
    }

    private fun rollback(previous: EnrollmentStateSnapshot) {
        // Every snapshot came from this lifecycle, so the exact restore is a
        // bounded, validation-backed compensation operation.
        lifecycle.restoreExact(previous)
    }

    private fun rejected(code: EnrollmentErrorCode): EnrollmentResult.Rejected =
        EnrollmentResult.Rejected(EnrollmentError(code))
}
