package com.lumina.ui.navigation

import com.lumina.domain.model.ConnectionProfile
import com.lumina.ui.viewmodel.session.SessionCredentialKind
import com.lumina.ui.viewmodel.session.requiredSessionCredential
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * [SessionLaunchController] sequencing, mirroring LuminaNavHost's wiring: the
 * real [LuminaNavigationPolicy] decides whether a session may open, the real
 * [SessionLaunchGate] deduplicates, and the back stack / snackbar become
 * recording lambdas. These cover the NavHost behaviours that need no Compose
 * runtime: double-tap dedup, dialog-cancel, one push per launch, and
 * relaunch after the session route pops.
 */
class SessionLaunchControllerTest {
    private val profile = ConnectionProfile(id = "office", hostId = "office", name = "Office")

    private class Harness(
        val controller: SessionLaunchController,
        val pushes: MutableList<LuminaSessionRoute>,
        val failures: MutableList<Exception>,
    )

    private fun harness(
        resolveProfile: suspend (String) -> ConnectionProfile = { profile },
        requiredCredential: suspend (ConnectionProfile, String) -> SessionCredentialKind? = { _, _ -> null },
    ): Harness {
        val pushes = mutableListOf<LuminaSessionRoute>()
        val failures = mutableListOf<Exception>()
        return Harness(
            SessionLaunchController(
                shouldOpenSession = LuminaNavigationPolicy::shouldOpenSession,
                resolveProfile = resolveProfile,
                requiredCredential = requiredCredential,
                openSession = { hostId, companionMode -> pushes.add(LuminaSessionRoute(hostId, companionMode)) },
                onPreflightFailed = { failures.add(it) },
            ),
            pushes,
            failures,
        )
    }

    @Test
    fun nativeLaunchOpensBeforeAnyUnrelatedCredentialBackendIsAvailable() = runTest {
        val native = ConnectionProfile(id = "cert_fixture", hostId = "cert_fixture", name = "Paired computer")
        val harness = harness(
            resolveProfile = { native },
            requiredCredential = { profile, hostId ->
                requiredSessionCredential(profile, hostId) {
                    error("Credential cipher backend is unavailable")
                }
            },
        )
        harness.controller.requestSession(SessionLaunchGate(), LuminaHomeRoute, native.hostId)
        assertEquals(listOf(LuminaSessionRoute(native.hostId)), harness.pushes)
        assertTrue(harness.failures.isEmpty())
    }

    @Test
    fun selectedProtocolCredentialFailureStillCancelsLaunchAndIsReported() = runTest {
        val vnc = ConnectionProfile(id = "vnc_fixture", hostId = "vnc://office:5900", name = "Office")
        val failure = IllegalStateException("Credential backend is temporarily unavailable")
        val harness = harness(
            resolveProfile = { vnc },
            requiredCredential = { profile, hostId ->
                requiredSessionCredential(profile, hostId) { throw failure }
            },
        )
        harness.controller.requestSession(SessionLaunchGate(), LuminaHomeRoute, vnc.hostId)
        assertTrue(harness.pushes.isEmpty())
        assertSame(failure, harness.failures.single())
    }

    @Test
    fun cancellingPreflightDoesNotReportFailureAndReleasesTheGate() = runTest {
        val entered = CompletableDeferred<Unit>()
        val harness = harness(resolveProfile = {
            entered.complete(Unit)
            awaitCancellation()
        })
        val gate = SessionLaunchGate()
        val pending = launch { harness.controller.requestSession(gate, LuminaHomeRoute, "office") }
        entered.await()
        pending.cancelAndJoin()
        assertTrue(harness.failures.isEmpty())
        assertTrue(harness.pushes.isEmpty())
        assertTrue(gate.begin())
        gate.finishResolving()
    }

    @Test
    fun doubleTapWhileResolvingPushesExactlyOneRoute() = runTest {
        val release = CompletableDeferred<Unit>()
        val harness = harness(resolveProfile = { hostId ->
            release.await()
            profile.copy(id = hostId, hostId = hostId)
        })
        val gate = SessionLaunchGate()
        val first = async { harness.controller.requestSession(gate, LuminaHomeRoute, "office") }
        // Give the first request a chance to reach its suspension point.
        testScheduler.runCurrent()

        // The second tap lands while the profile resolve is still in flight.
        val second = async { harness.controller.requestSession(gate, LuminaHomeRoute, "office") }
        testScheduler.runCurrent()
        second.await()

        assertTrue(harness.pushes.isEmpty(), "No route may be pushed before the resolve finishes")
        release.complete(Unit)
        awaitAll(first)

        assertEquals(listOf(LuminaSessionRoute("office")), harness.pushes, "One launch, one push")
        assertTrue(harness.failures.isEmpty())
    }

    @Test
    fun credentialDialogOfferDoesNotPushAndCancelKeepsTheGateUsable() = runTest {
        val harness = harness(requiredCredential = { _, _ -> SessionCredentialKind.VNC })
        val gate = SessionLaunchGate()

        harness.controller.requestSession(gate, LuminaHomeRoute, "office", companionMode = true)

        assertNull(harness.pushes.singleOrNull(), "A credential launch waits for the dialog, no push")
        val pending = gate.pending
        assertTrue(pending != null && pending.hostId == "office" && pending.companionMode, "Dialog input is offered through the gate")

        // Dialog dismiss: NavHost's cancelLaunch path.
        gate.cancel()
        assertNull(gate.pending)

        // The stale dialog submit is rejected by the same gate contract NavHost uses.
        assertTrue(pending != null && !gate.take(pending), "A cancelled dialog must not launch a session")

        // The gate was released, so a retry goes through the same flow: the
        // still-unauthenticated host re-offers the dialog instead of pushing.
        harness.controller.requestSession(gate, LuminaHomeRoute, "office")
        assertTrue(gate.pending != null && harness.pushes.isEmpty(), "Cancel must allow asking for credentials again")

        // Once credentials exist (saved while the dialog was open), the launch pushes directly.
        gate.cancel()
        val direct = harness()
        val directGate = SessionLaunchGate()
        direct.controller.requestSession(directGate, LuminaHomeRoute, "office")
        assertEquals(listOf(LuminaSessionRoute("office")), direct.pushes)
    }

    @Test
    fun resolveFailureCancelsLaunchSurfacesSnackbarAndFreesTheGate() = runTest {
        var attempts = 0
        val harness = harness(resolveProfile = { hostId ->
            attempts++
            if (attempts == 1) throw IllegalStateException("vault unreadable") else profile.copy(id = hostId, hostId = hostId)
        })
        val gate = SessionLaunchGate()

        harness.controller.requestSession(gate, LuminaHomeRoute, "office")

        assertEquals(1, attempts)
        assertEquals(1, harness.failures.size, "The NavHost snackbar/cancel callback runs once")
        assertTrue(harness.pushes.isEmpty())

        harness.controller.requestSession(gate, LuminaHomeRoute, "office")
        assertEquals(listOf(LuminaSessionRoute("office")), harness.pushes, "A failed preflight must not wedge the gate")
    }

    @Test
    fun sessionOnTopBlocksRelaunchUntilTheRoutePops() = runTest {
        val harness = harness()
        val gate = SessionLaunchGate()
        val backStack = mutableListOf<Any>(LuminaHomeRoute)

        fun topRoute(): Any? = backStack.lastOrNull()
        suspend fun requestAgain() = harness.controller.requestSession(gate, topRoute(), "office")

        requestAgain()
        backStack.add(harness.pushes.single())
        assertEquals(LuminaSessionRoute("office"), topRoute())

        // Session already on top for this host: policy says no, nothing is pushed.
        requestAgain()
        assertEquals(1, harness.pushes.size)

        // A different host still opens over the current session.
        harness.controller.requestSession(gate, topRoute(), "studio")
        assertEquals(listOf(LuminaSessionRoute("office"), LuminaSessionRoute("studio")), harness.pushes)
        backStack.add(harness.pushes.last())

        // Both session routes pop (NavHost onRoutePopped), leaving home on top.
        repeat(2) { backStack.removeAt(backStack.lastIndex) }
        assertEquals(LuminaHomeRoute, topRoute())

        requestAgain()
        assertEquals(3, harness.pushes.size, "A popped session can be relaunched")
        assertTrue(harness.failures.isEmpty())
    }

    @Test
    fun secondHostRequestIsDroppedWhileAnotherResolves() = runTest {
        // NavHost has a single launch in flight thanks to the gate: a tap on a
        // different computer while one resolve is pending is dropped, not queued.
        val order = Channel<String>(capacity = 2)
        val harness = harness(
            resolveProfile = { hostId ->
                if (hostId == "office") {
                    order.receive()
                    profile
                } else {
                    profile.copy(id = hostId, hostId = hostId)
                }
            },
        )
        val gate = SessionLaunchGate()

        val office = async { harness.controller.requestSession(gate, LuminaHomeRoute, "office") }
        testScheduler.runCurrent()
        val studio = async { harness.controller.requestSession(gate, LuminaHomeRoute, "studio") }
        testScheduler.runCurrent()
        studio.await()

        assertTrue(harness.pushes.isEmpty(), "The pending resolve blocks every other launch")

        order.send("go")
        office.await()
        assertEquals(listOf(LuminaSessionRoute("office")), harness.pushes, "Only the in-flight request completes its launch")
        assertTrue(harness.failures.isEmpty())
    }
}
