package com.lumina.ui.viewmodel.session

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.lumina.domain.db.LuminaDatabase
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.model.VideoCodec
import com.lumina.domain.security.CredentialVault
import com.lumina.engine.sunshine.SunshineServerInfo
import com.lumina.engine.sunshine.SunshineStreamController
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.engine.sunshine.SunshineStreamRequest
import com.lumina.ui.viewmodel.SessionConnectionState
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import com.lumina.ui.viewmodel.SessionVideoState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.orbitmvi.orbit.OrbitContainer
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.orbitContainer
import org.orbitmvi.orbit.syntax.Syntax
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import com.lumina.engine.sunshine.SunshineEndpoint as NativeSunshineEndpoint

/** Real Orbit lifecycle intents; only the native start/probe boundary is replaced. */
@OptIn(ExperimentalCoroutinesApi::class)
class SunshineLifecycleRecoveryTest {
    private val initial = SessionUiState(
        connection = SessionConnectionState(
            hostId = "box",
            resolvedEndpoint = "box.local",
            connectionStatus = ConnectionStatus.CONNECTED,
            sunshineOnly = true,
        ),
        video = SessionVideoState(
            sunshineSelectedCodec = VideoCodec.H264,
        ),
    )
    private val serverInfo = SunshineServerInfo("Box", "box", 1u, true)

    private class Host(scope: CoroutineScope, initial: SessionUiState) :
        OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect> {
        override val container: OrbitContainer<SessionUiState, SessionUiState, SessionSideEffect> = scope.orbitContainer(initial)
        val executions = mutableListOf<IntentExecution>()
        val submitted = mutableListOf<Job>()

        override fun intent(registerIdling: Boolean, transformer: suspend Syntax<SessionUiState, SessionSideEffect>.() -> Unit): Job {
            val job = super.intent(registerIdling) {
                val execution = IntentExecution(requireNotNull(currentCoroutineContext()[Job]))
                executions += execution
                execution.job.invokeOnCompletion { execution.completionCause = it }
                transformer()
            }
            submitted += job
            return job
        }

        fun replaceState(next: SessionUiState) = intent { reduce { next } }
    }

    private data class IntentExecution(val job: Job, var completionCause: Throwable? = null)

    private class Backend(private val probeResponse: suspend (NativeSunshineEndpoint) -> Result<SunshineServerInfo>) :
        SunshineStartBackend {
        override var phase = SunshineStreamPhase.IDLE
        var probes = 0
        var stops = 0
        val requests = mutableListOf<SunshineStreamRequest>()

        override fun codecs() = setOf("h264")

        override suspend fun probe(endpoint: NativeSunshineEndpoint): Result<SunshineServerInfo> {
            probes++
            return probeResponse(endpoint)
        }

        override fun start(request: SunshineStreamRequest) {
            requests += request
            phase = SunshineStreamPhase.CONNECTING
        }

        override fun stop() {
            stops++
            phase = SunshineStreamPhase.IDLE
        }
    }

    private class Fixture(val host: Host, val orchestrator: SunshineSessionOrchestrator, val backend: Backend) {
        suspend fun settleLatestIntent() {
            host.submitted.lastOrNull()?.join()
        }

        suspend fun settleAllIntents() {
            host.submitted.toList().forEach { it.join() }
        }
    }

    private suspend fun TestScope.withOrchestrator(
        companion: Boolean = true,
        probe: suspend (NativeSunshineEndpoint) -> Result<SunshineServerInfo> = { Result.success(serverInfo) },
        assertions: suspend (Fixture) -> Unit,
    ) {
        val sql = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        LuminaDatabase.Schema.create(sql)
        val vault = CredentialVault(LuminaDatabase(sql))
        vault.saveSunshineIdentity("box", "Box", "test-identity")
        val host = Host(backgroundScope, initial)
        val backend = Backend(probe)
        val controller = SunshineStreamController()
        val orchestrator = SunshineSessionOrchestrator(
            host,
            backgroundScope,
            vault,
            controller,
            { companion },
            { StreamQualityProfiles.Sharp4K },
            backend,
        )
        try {
            assertions(Fixture(host, orchestrator, backend))
        } finally {
            orchestrator.close()
            sql.close()
        }
    }

    @Test
    fun foregroundAfterExplicitDisconnectCannotOpenAStream() = runTest {
        withOrchestrator { fixture ->
            fixture.orchestrator.stopForDisconnect()
            val disconnected = initial.copy(
                connection = initial.connection.copy(
                    connectionStatus = ConnectionStatus.DISCONNECTED,
                ),
            )
            fixture.host.replaceState(disconnected).join()
            fixture.orchestrator.resumeSunshineStream()
            fixture.settleAllIntents()
            assertEquals(0, fixture.backend.probes)
            assertTrue(fixture.backend.requests.isEmpty())
            assertEquals(disconnected, fixture.host.container.stateFlow.value)
        }
    }

    @Test
    fun repeatedForegroundWhileResumeProbeIsHeldStartsOnlyOnce() = runTest {
        val entered = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Result<SunshineServerInfo>>()
        withOrchestrator(probe = {
            entered.complete(Unit)
            reply.await()
        }) { fixture ->
            fixture.orchestrator.stopSunshineStream()
            fixture.settleLatestIntent()
            fixture.orchestrator.resumeSunshineStream()
            entered.await()
            fixture.orchestrator.resumeSunshineStream()
            runCurrent()
            reply.complete(Result.success(serverInfo))
            fixture.settleAllIntents()
            assertEquals(1, fixture.backend.probes, "Repeated foreground must retain the already-owned recovery")
            assertEquals(1, fixture.backend.requests.size)
        }
    }

    @Test
    fun foregroundWhileAlreadyForegroundCannotRetireManualRecovery() = runTest {
        val entered = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Result<SunshineServerInfo>>()
        withOrchestrator(companion = false, probe = {
            entered.complete(Unit)
            reply.await()
        }) { fixture ->
            val pending = fixture.orchestrator.startSunshineStream()
            entered.await()
            fixture.orchestrator.resumeSunshineStream()
            runCurrent()
            reply.complete(Result.success(serverInfo))
            pending.join()
            fixture.settleAllIntents()
            assertEquals(1, fixture.backend.probes)
            assertEquals(1, fixture.backend.requests.size, "An initial/repeated foreground event must not cancel manual recovery")
        }
    }

    @Test
    fun backgroundDuringProbeDoesNotPublishFailureOrStartVideo() = runTest {
        val entered = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Result<SunshineServerInfo>>()
        withOrchestrator(probe = {
            entered.complete(Unit)
            reply.await()
        }) { fixture ->
            val pending = fixture.orchestrator.startSunshineStream()
            entered.await()
            fixture.orchestrator.stopSunshineStream()
            fixture.settleLatestIntent()
            reply.complete(Result.failure(IllegalStateException("fixture network interrupted")))
            pending.join()
            fixture.settleAllIntents()
            assertTrue(fixture.backend.requests.isEmpty())
            assertEquals(null, fixture.host.container.stateFlow.value.video.sunshineErrorMessage)
            assertEquals(ConnectionStatus.CONNECTED, fixture.host.container.stateFlow.value.connection.connectionStatus)
        }
    }

    @Test
    fun videoOffRetiresAHeldForegroundRecovery() = runTest {
        val entered = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Result<SunshineServerInfo>>()
        withOrchestrator(probe = {
            entered.complete(Unit)
            reply.await()
        }) { fixture ->
            fixture.orchestrator.stopSunshineStream()
            fixture.settleLatestIntent()
            fixture.orchestrator.resumeSunshineStream()
            entered.await()
            fixture.orchestrator.setSunshineVideoEnabled(false)
            fixture.settleLatestIntent()
            reply.complete(Result.success(serverInfo))
            fixture.settleAllIntents()
            assertTrue(fixture.backend.requests.isEmpty())
            assertEquals(false, fixture.host.container.stateFlow.value.video.sunshineVideoEnabled)
            assertEquals(null, fixture.host.container.stateFlow.value.video.sunshineErrorMessage)
        }
    }

    @Test
    fun replacementSessionCannotReceiveTheOldForegroundResult() = runTest {
        val entered = CompletableDeferred<Unit>()
        val reply = CompletableDeferred<Result<SunshineServerInfo>>()
        withOrchestrator(probe = {
            entered.complete(Unit)
            reply.await()
        }) { fixture ->
            fixture.orchestrator.stopSunshineStream()
            fixture.settleLatestIntent()
            fixture.orchestrator.resumeSunshineStream()
            entered.await()
            val replacement = initial.copy(
                connection = initial.connection.copy(
                    hostId = "studio",
                    resolvedEndpoint = "studio.local",
                ),
                video = initial.video.copy(
                    sunshineSelectedCodec = VideoCodec.AV1,
                ),
            )
            fixture.host.replaceState(replacement).join()
            reply.complete(Result.success(serverInfo))
            fixture.settleAllIntents()
            assertTrue(fixture.backend.requests.isEmpty())
            assertEquals(replacement, fixture.host.container.stateFlow.value)
        }
    }

    @Test
    fun canceledProbeResultCancelsTheActualIntentWithoutFailureFeedback() = runTest {
        val cancelled = CancellationException("owner retired")
        withOrchestrator(probe = { Result.failure(cancelled) }) { fixture ->
            fixture.orchestrator.startSunshineStream().join()
            fixture.settleAllIntents()
            val execution = fixture.host.executions.single()
            assertTrue(execution.job.isCancelled)
            assertSame(cancelled, execution.completionCause)
            assertTrue(fixture.backend.requests.isEmpty())
            assertEquals(initial, fixture.host.container.stateFlow.value)
        }
    }
}
