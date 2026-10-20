package com.lumina.ui.viewmodel.session

import com.lumina.engine.access.AccessAnswer
import com.lumina.engine.access.PendingComputerAccess
import com.lumina.ui.text.verbatim
import com.lumina.ui.viewmodel.SessionConnectionState
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.orbitmvi.orbit.OrbitContainer
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.orbitContainer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Real Orbit intents with independently delayed network establishment and host answers. */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionAccessAskTest {
    private class Host(scope: CoroutineScope, sideEffectCapacity: Int = Int.MAX_VALUE) :
        OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect> {
        override val container: OrbitContainer<SessionUiState, SessionUiState, SessionSideEffect> = scope.orbitContainer(
            SessionUiState(connection = SessionConnectionState(hostId = "office", hostDisplayName = "Office")),
            buildSettings = { sideEffectBufferSize = sideEffectCapacity },
        )
    }

    private class Pending(override val securityCode: String) : PendingComputerAccess {
        val entered = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<AccessAnswer>()
        var cancellations = 0
        var answerCalls = 0

        override suspend fun answer(): AccessAnswer {
            answerCalls++
            entered.complete(Unit)
            return reply.await()
        }

        // A reply may already be in flight when withdrawal reaches the host.
        override fun cancel() {
            cancellations++
        }
    }

    private fun granted() = AccessAnswer(
        granted = true,
        message = null,
        hostName = "Office",
        address = "office.test:4435",
        fingerprintHex = "ab".repeat(32),
        credential = "synthetic-test-credential",
        deviceId = "synthetic-test-device",
        scopes = listOf("view", "input"),
    )

    @Test
    fun cancelWhileReachingWithdrawsLatePromptWithoutWaitingForOrImportingItsAnswer() = runTest {
        val host = Host(backgroundScope)
        val reaching = CompletableDeferred<Unit>()
        val established = CompletableDeferred<PendingComputerAccess>()
        val pending = Pending("123 456")
        val imported = mutableListOf<String>()
        val connected = mutableListOf<String>()
        val controller = SessionAccessAsk(
            host,
            requestAccess = { _, _ ->
                reaching.complete(Unit)
                established.await()
            },
            deviceName = { "Test device" },
            importPairing = {
                imported += it
                Result.success("paired-office")
            },
            connect = connected::add,
        ).apply { accessAddress = "office.test:4435" }

        val asking = controller.ask()
        reaching.await()
        controller.cancel().join()
        established.complete(pending)
        asking.join()
        runCurrent()

        assertEquals(1, pending.cancellations)
        assertEquals(0, pending.answerCalls)
        assertNull(host.container.stateFlow.value.connection.accessAsk)
        assertTrue(imported.isEmpty())
        assertTrue(connected.isEmpty())
    }

    @Test
    fun withdrawnAnswerCannotPairOrOverwriteTheReplacementPrompt() = runTest {
        val host = Host(backgroundScope)
        val old = Pending("123 456")
        val replacement = Pending("654 321")
        val imported = mutableListOf<String>()
        val connected = mutableListOf<String>()
        var attempts = 0
        val controller = SessionAccessAsk(
            host,
            requestAccess = { _, _ -> if (attempts++ == 0) old else replacement },
            deviceName = { "Test device" },
            importPairing = {
                imported += it
                Result.success("paired-office")
            },
            connect = connected::add,
        ).apply { accessAddress = "office.test:4435" }

        val first = controller.ask()
        old.entered.await()
        controller.cancel().join()
        val second = controller.ask()
        replacement.entered.await()
        old.reply.complete(granted())
        first.join()
        runCurrent()

        assertEquals(1, old.cancellations)
        assertEquals("654 321", host.container.stateFlow.value.connection.accessAsk?.code)
        assertTrue(imported.isEmpty())
        assertTrue(connected.isEmpty())

        replacement.reply.complete(granted())
        second.join()
        runCurrent()
        assertEquals(1, imported.size)
        assertEquals(listOf("paired-office"), connected)
        assertNull(host.container.stateFlow.value.connection.accessAsk)
        assertNull(controller.accessAddress)
    }

    @Test
    fun lateEstablishmentFailureCannotReplaceNewSecurityCodeWithAnError() = runTest {
        val host = Host(backgroundScope)
        val reaching = CompletableDeferred<Unit>()
        val oldEstablishment = CompletableDeferred<PendingComputerAccess>()
        val replacement = Pending("654 321")
        var attempts = 0
        val controller = SessionAccessAsk(
            host,
            requestAccess = { _, _ ->
                if (attempts++ == 0) {
                    reaching.complete(Unit)
                    oldEstablishment.await()
                } else {
                    replacement
                }
            },
            deviceName = { "Test device" },
            importPairing = { error("No request was accepted") },
            connect = { error("No request was accepted") },
        ).apply { accessAddress = "office.test:4435" }

        val first = controller.ask()
        reaching.await()
        controller.cancel().join()
        controller.ask()
        replacement.entered.await()
        oldEstablishment.completeExceptionally(IllegalStateException("old request failed"))
        first.join()
        runCurrent()

        val prompt = host.container.stateFlow.value.connection.accessAsk
        assertEquals("654 321", prompt?.code)
        assertNull(prompt?.error)
    }

    @Test
    fun retirementWithdrawsSynchronouslyAndRejectsLateAnswersBeforeTeardownRuns() = runTest {
        val host = Host(backgroundScope)
        val pending = Pending("123 456")
        val controller = SessionAccessAsk(
            host,
            requestAccess = { _, _ -> pending },
            deviceName = { "Test device" },
            importPairing = { error("Retired requests must not import") },
            connect = { error("Retired requests must not connect") },
        ).apply { accessAddress = "office.test:4435" }

        val asking = controller.ask()
        pending.entered.await()
        controller.retire()
        assertEquals(1, pending.cancellations)
        pending.reply.complete(granted())
        asking.join()
    }

    @Test
    fun cancelDuringPairingCancelsImportAndCannotConnectOrClearTheNextPrompt() = runTest {
        val host = Host(backgroundScope)
        val first = Pending("123 456")
        val replacement = Pending("654 321")
        val importing = CompletableDeferred<Unit>()
        val neverComplete = CompletableDeferred<Unit>()
        var importCancelled = false
        var attempts = 0
        val connected = mutableListOf<String>()
        val controller = SessionAccessAsk(
            host,
            requestAccess = { _, _ -> if (attempts++ == 0) first else replacement },
            deviceName = { "Test device" },
            importPairing = {
                importing.complete(Unit)
                try {
                    neverComplete.await()
                    Result.success("paired-office")
                } finally {
                    importCancelled = true
                }
            },
            connect = connected::add,
        ).apply { accessAddress = "office.test:4435" }

        val asking = controller.ask()
        first.entered.await()
        first.reply.complete(granted())
        importing.await()
        controller.cancel().join()
        controller.ask()
        replacement.entered.await()
        asking.join()
        runCurrent()

        assertTrue(importCancelled)
        assertTrue(connected.isEmpty())
        assertEquals("654 321", host.container.stateFlow.value.connection.accessAsk?.code)
    }

    @Test
    fun retirementAfterImportWhileSuccessPublicationIsBlockedCannotReconnectTheOldHost() = runTest {
        val host = Host(backgroundScope, sideEffectCapacity = 1)
        // Fill the actual Orbit effect cache. The success toast must now wait
        // for a subscriber, independently of the completed pairing import.
        host.intent { postSideEffect(SessionSideEffect.ShowToast(verbatim("earlier notice"))) }.join()
        val pending = Pending("123 456")
        val imported = CompletableDeferred<Unit>()
        val connected = mutableListOf<String>()
        val controller = SessionAccessAsk(
            host,
            requestAccess = { _, _ -> pending },
            deviceName = { "Test device" },
            importPairing = {
                imported.complete(Unit)
                Result.success("old-office")
            },
            connect = connected::add,
        ).apply { accessAddress = "office.test:4435" }

        val asking = controller.ask()
        pending.entered.await()
        pending.reply.complete(granted())
        imported.await()
        host.container.stateFlow.first { it.connection.accessAsk == null }
        assertTrue(connected.isEmpty(), "A full success-effect cache must hold the real publication path")
        controller.retire()
        val collector = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { host.container.sideEffectFlow.collect {} }
        asking.join()
        runCurrent()

        assertTrue(connected.isEmpty(), "Retiring after import must still prevent a late connect")
        collector.cancel()
    }

    @Test
    fun successfulSelfConnectCanRetireItsRequestWithoutCancellingTheCaller() = runTest {
        val host = Host(backgroundScope)
        val pending = Pending("123 456")
        val connected = mutableListOf<String>()
        lateinit var controller: SessionAccessAsk
        controller = SessionAccessAsk(
            host,
            requestAccess = { _, _ -> pending },
            deviceName = { "Test device" },
            importPairing = { Result.success("paired-office") },
            connect = {
                controller.retire()
                connected += it
            },
        ).apply { accessAddress = "office.test:4435" }
        val asking = controller.ask()
        pending.entered.await()
        pending.reply.complete(granted())
        asking.join()
        assertEquals(listOf("paired-office"), connected)
        assertTrue(!asking.isCancelled)
    }
}
