package com.lumina.engine.protocol

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame

class NativeControlLeaseTest {
    @Test
    fun viewingDoesNotAcquireAndConcurrentFirstInputsShareOneAcquisition() = runBlocking {
        val fixture = Fixture()
        val entered = CompletableDeferred<Unit>()
        val respond = CompletableDeferred<Unit>()
        fixture.beforeResponse = {
            entered.complete(Unit)
            respond.await()
        }
        try {
            assertFalse(fixture.calls.tryReceive().isSuccess)
            val inputs = List(20) { async { fixture.owner.ensure() } }
            entered.await()
            assertEquals(0, fixture.profileApplications)
            respond.complete(Unit)
            inputs.awaitAll()
            fixture.expect("control_lease_acquire", "control_lease_renew")
            assertFalse(fixture.calls.tryReceive().isSuccess)
            assertEquals(1, fixture.profileApplications)
        } finally {
            respond.complete(Unit)
            fixture.owner.close()
        }
    }

    @Test
    fun backgroundRenewalKeepsHeldKeysAuthorizedWithoutFurtherInput() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.owner.ensure()
            fixture.expect("control_lease_acquire", "control_lease_renew")
            repeat(4) {
                fixture.now += 10_000
                fixture.ticks.send(Unit)
                fixture.expect("control_lease_renew")
                fixture.owner.ensure()
            }
            assertEquals(1, fixture.profileApplications)
        } finally {
            fixture.owner.close()
        }
    }

    @Test
    fun pendingRenewalDoesNotParkInputsWithinTheConfirmedLeaseMargin() = runBlocking {
        val fixture = Fixture()
        val entered = CompletableDeferred<Unit>()
        val respond = CompletableDeferred<Unit>()
        try {
            fixture.owner.ensure()
            fixture.expect("control_lease_acquire", "control_lease_renew")
            fixture.beforeResponse = {
                entered.complete(Unit)
                respond.await()
            }
            fixture.now = 10_000
            fixture.ticks.send(Unit)
            entered.await()
            fixture.expect("control_lease_renew")
            withTimeout(500) {
                List(20) { async { fixture.owner.ensure() } }.awaitAll()
            }
            assertFalse(fixture.calls.tryReceive().isSuccess)

            // Ten seconds of the original TTL remain here. No optimistic
            // admission is allowed beyond the conservative confirmation margin.
            fixture.now = 20_000
            val needsConfirmation = async { fixture.owner.ensure() }
            yield()
            assertFalse(needsConfirmation.isCompleted)
            respond.complete(Unit)
            withTimeout(2000) { needsConfirmation.await() }
            assertEquals(1, fixture.profileApplications)
        } finally {
            respond.complete(Unit)
            fixture.owner.close()
        }
    }

    @Test
    fun pendingRenewalDenialImmediatelyRemovesTheConfirmedFastPath() = runBlocking {
        val fixture = Fixture()
        val entered = CompletableDeferred<Unit>()
        val respond = CompletableDeferred<Unit>()
        val denial = DeniedProtocolOperation("Control was revoked")
        try {
            fixture.owner.ensure()
            fixture.expect("control_lease_acquire", "control_lease_renew")
            fixture.beforeResponse = {
                entered.complete(Unit)
                respond.await()
            }
            fixture.now = 10_000
            val renewal = async {
                assertSame(denial, assertFailsWith<DeniedProtocolOperation> { fixture.owner.ensure() })
            }
            entered.await()
            withTimeout(500) { fixture.owner.ensure() }
            fixture.error = denial
            respond.complete(Unit)
            renewal.await()
            assertSame(denial, assertFailsWith<DeniedProtocolOperation> { fixture.owner.ensure() })
            fixture.expect("control_lease_renew")
            assertFalse(fixture.calls.tryReceive().isSuccess)
        } finally {
            respond.complete(Unit)
            fixture.owner.close()
        }
    }

    @Test
    fun closingDuringPendingRenewalRejectsInputsBeforeTheReplyArrives() = runBlocking {
        val fixture = Fixture()
        val entered = CompletableDeferred<Unit>()
        val respond = CompletableDeferred<Unit>()
        try {
            fixture.owner.ensure()
            fixture.expect("control_lease_acquire", "control_lease_renew")
            fixture.beforeResponse = {
                entered.complete(Unit)
                respond.await()
            }
            fixture.now = 10_000
            val renewal = async {
                assertFailsWith<UnavailableProtocolOperation> { fixture.owner.ensure() }
            }
            entered.await()
            fixture.expect("control_lease_renew")
            withTimeout(500) { fixture.owner.ensure() }
            fixture.owner.close()
            withTimeout(500) {
                assertFailsWith<UnavailableProtocolOperation> { fixture.owner.ensure() }
            }
            respond.complete(Unit)
            renewal.await()
            assertFalse(fixture.calls.tryReceive().isSuccess)
        } finally {
            respond.complete(Unit)
            fixture.owner.close()
        }
    }

    @Test
    fun expiryAfterSleepReacquiresAndRenewsBeforePermittingMutation() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.owner.ensure()
            fixture.expect("control_lease_acquire", "control_lease_renew")
            fixture.now = 31_000
            fixture.owner.ensure()
            fixture.expect("control_lease_acquire", "control_lease_renew")
        } finally {
            fixture.owner.close()
        }
    }

    @Test
    fun deniedOwnerDoesNotFloodRequestsAndRetriesAfterBackoff() = runBlocking {
        val fixture = Fixture()
        val denial = DeniedProtocolOperation("Another viewer controls this computer")
        fixture.error = denial
        try {
            assertSame(denial, assertFailsWith<DeniedProtocolOperation> { fixture.owner.ensure() })
            fixture.expect("control_lease_acquire")
            repeat(20) { assertFailsWith<DeniedProtocolOperation> { fixture.owner.ensure() } }
            assertFalse(fixture.calls.tryReceive().isSuccess)
            assertEquals(0, fixture.profileApplications)
            fixture.error = null
            fixture.now = 1000
            fixture.owner.ensure()
            fixture.expect("control_lease_acquire", "control_lease_renew")
        } finally {
            fixture.owner.close()
        }
    }

    @Test
    fun oldAcknowledgmentCannotEnableControlAfterSessionRetirement() = runBlocking {
        val fixture = Fixture()
        val entered = CompletableDeferred<Unit>()
        val respond = CompletableDeferred<Unit>()
        fixture.beforeResponse = {
            entered.complete(Unit)
            respond.await()
        }
        try {
            val pending = async {
                assertFailsWith<UnavailableProtocolOperation> { fixture.owner.ensure() }
            }
            entered.await()
            fixture.owner.close()
            respond.complete(Unit)
            pending.await()
            fixture.expect("control_lease_acquire")
            assertFalse(fixture.calls.tryReceive().isSuccess)
            assertEquals(0, fixture.profileApplications)
        } finally {
            respond.complete(Unit)
            fixture.owner.close()
        }
    }

    @Test
    fun cancellationIsPropagatedAndUnknownOwnershipGetsAFreshTtl() = runBlocking {
        val fixture = Fixture()
        fixture.error = CancellationException("screen closed")
        try {
            assertFailsWith<CancellationException> { fixture.owner.ensure() }
            fixture.expect("control_lease_acquire")
            fixture.error = null
            fixture.owner.ensure()
            fixture.expect("control_lease_acquire", "control_lease_renew")
        } finally {
            fixture.owner.close()
        }
    }

    @Test
    fun renewalFailureRevokesLocalOwnershipUntilAcquisitionSucceeds() = runBlocking {
        val fixture = Fixture()
        try {
            fixture.owner.ensure()
            fixture.expect("control_lease_acquire", "control_lease_renew")
            fixture.now = 10_000
            fixture.error = FailedProtocolOperation("lease lost")
            assertFailsWith<FailedProtocolOperation> { fixture.owner.ensure() }
            fixture.expect("control_lease_renew")
            fixture.now = 11_000
            fixture.error = null
            fixture.owner.ensure()
            fixture.expect("control_lease_acquire", "control_lease_renew")
        } finally {
            fixture.owner.close()
        }
    }

    private class Fixture {
        var now = 0L
        var error: Throwable? = null
        var profileApplications = 0
        var beforeResponse: suspend () -> Unit = {}
        val calls = Channel<DesktopCompanionAction>(Channel.UNLIMITED)
        val ticks = Channel<Unit>()
        val owner = NativeControlLease(
            isCurrent = { true },
            request = { action ->
                calls.send(action)
                beforeResponse()
                error?.let { throw it }
            },
            onFirstControl = { profileApplications++ },
            nowMillis = { now },
            renewalDelay = { ticks.receive() },
        )

        suspend fun expect(vararg actions: String) {
            for (action in actions) {
                val call = withTimeout(2000) { calls.receive() }
                assertEquals(action, call.type)
                assertEquals("{\"ttl_millis\":30000}", call.target)
            }
        }
    }
}
