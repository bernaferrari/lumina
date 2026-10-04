package com.lumina.ui.viewmodel.session

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.lumina.domain.db.LuminaDatabase
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.security.CredentialVault
import com.lumina.engine.sunshine.SunshineServerInfo
import com.lumina.engine.sunshine.SunshineStreamController
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.engine.sunshine.SunshineStreamRequest
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.orbitContainer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Actual orchestrator method admission; no Sunshine server/network/media opened. */
class SunshineProbeFailureBoundaryTest {
    private class Host(scope: CoroutineScope) : OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect> {
        override val container = scope.orbitContainer<SessionUiState, SessionSideEffect>(SessionUiState())
    }

    private class Backend : SunshineStartBackend {
        override val phase = SunshineStreamPhase.IDLE
        var failure: Exception? = null
        var resultFailure: Exception? = null
        val probes = mutableListOf<com.lumina.engine.sunshine.SunshineEndpoint>()
        val info = SunshineServerInfo("Fixture", "fixture-id", 1u, false)
        override fun codecs() = setOf("h264")
        override fun start(request: SunshineStreamRequest) = Unit
        override fun stop() = Unit
        override suspend fun probe(endpoint: com.lumina.engine.sunshine.SunshineEndpoint): Result<SunshineServerInfo> {
            probes += endpoint
            failure?.let { throw it }
            return resultFailure?.let { Result.failure(it) } ?: Result.success(info)
        }
    }

    private class Fixture(scope: CoroutineScope) : AutoCloseable {
        private val sql = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        val host = Host(scope)
        val backend = Backend()
        val orchestrator: SunshineSessionOrchestrator
        init {
            LuminaDatabase.Schema.create(sql)
            orchestrator = SunshineSessionOrchestrator(
                host,
                scope,
                CredentialVault(LuminaDatabase(sql)),
                SunshineStreamController(),
                { false },
                { StreamQualityProfiles.Sharp4K },
                backend,
            )
        }
        override fun close() {
            orchestrator.close()
            sql.close()
        }
    }

    @Test
    fun invalidEndpointReturnsFailureBeforeAnyBackendProbe() = runTest {
        Fixture(backgroundScope).use { fixture ->
            val before = fixture.host.container.stateFlow.value
            val result = fixture.orchestrator.probeHost(SunshineEndpoint("<redacted>", null))
            assertTrue(result.isFailure)
            assertTrue(fixture.backend.probes.isEmpty())
            assertEquals(before, fixture.host.container.stateFlow.value)
        }
    }

    @Test
    fun thrownBackendFailureStaysInsideTheProbeResultBoundary() = runTest {
        Fixture(backgroundScope).use { fixture ->
            val failure = IllegalStateException("fixture relay unavailable")
            fixture.backend.failure = failure
            val result = fixture.orchestrator.probeHost(SunshineEndpoint("host", null))
            assertSame(failure, result.exceptionOrNull())
            assertEquals(1, fixture.backend.probes.size)
        }
    }

    @Test
    fun actualProbeCancellationPropagatesWithoutBecomingAnOrdinaryFailure() = runTest {
        Fixture(backgroundScope).use { fixture ->
            val cancellation = CancellationException("fixture owner stopped")
            fixture.backend.failure = cancellation
            val caught = assertFailsWith<CancellationException> {
                fixture.orchestrator.probeHost(SunshineEndpoint("host", null))
            }
            assertSame(cancellation, caught)
        }
    }

    @Test
    fun returnedCancellationCannotBecomeAnOptionalOrdinaryProbeFailure() = runTest {
        Fixture(backgroundScope).use { fixture ->
            val cancellation = CancellationException("fixture backend stopped")
            fixture.backend.resultFailure = cancellation
            val caught = assertFailsWith<CancellationException> {
                fixture.orchestrator.probeHost(SunshineEndpoint("host", null))
            }
            assertSame(cancellation, caught)
            assertEquals(1, fixture.backend.probes.size)
        }
    }

    @Test
    fun successfulProbePreservesTheValidatedIpv6EndpointAndResult() = runTest {
        Fixture(backgroundScope).use { fixture ->
            val result = fixture.orchestrator.probeHost(SunshineEndpoint("fd7a:115c:a1e0::1", 48000))
            assertSame(fixture.backend.info, result.getOrThrow())
            assertEquals(com.lumina.engine.sunshine.SunshineEndpoint("fd7a:115c:a1e0::1", 48000), fixture.backend.probes.single())
        }
    }

    @Test
    fun unparseableAddressFailureNeverEchoesPrivateUriInput() = runTest {
        Fixture(backgroundScope).use { fixture ->
            val result = fixture.orchestrator.probeHost("https:///?key=fixture-private-key")
            assertTrue(result.isFailure)
            assertFalse("fixture-private-key" in result.exceptionOrNull()?.message.orEmpty())
            assertTrue(fixture.backend.probes.isEmpty())
        }
    }
}
