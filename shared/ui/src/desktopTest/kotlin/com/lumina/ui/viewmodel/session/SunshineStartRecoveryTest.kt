package com.lumina.ui.viewmodel.session

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.lumina.domain.db.LuminaDatabase
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.security.CredentialVault
import com.lumina.engine.sunshine.SunshineServerInfo
import com.lumina.engine.sunshine.SunshineStreamController
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.engine.sunshine.SunshineStreamRequest
import com.lumina.ui.viewmodel.SessionConnectionState
import com.lumina.ui.viewmodel.SessionSideEffect
import com.lumina.ui.viewmodel.SessionUiState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.orbitContainer
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class SunshineStartRecoveryTest {
    private class Host(scope: CoroutineScope) : OrbitContainerHost<SessionUiState, SessionUiState, SessionSideEffect> {
        override val container = scope.orbitContainer<SessionUiState, SessionSideEffect>(
            SessionUiState(
                connection = SessionConnectionState(
                    hostId = "box",
                    resolvedEndpoint = "box.local",
                    sunshineOnly = true,
                    connectionStatus = ConnectionStatus.CONNECTED,
                ),
            ),
        )
    }
    private class Backend(override var phase: SunshineStreamPhase) : SunshineStartBackend {
        var starts = 0
        var stops = 0
        override fun codecs() = setOf("h264")
        override suspend fun probe(endpoint: com.lumina.engine.sunshine.SunshineEndpoint) =
            Result.success(SunshineServerInfo("Box", "box", 1u, true))
        override fun start(request: SunshineStreamRequest) {
            starts++
            phase = SunshineStreamPhase.CONNECTING
        }
        override fun stop() {
            stops++
            phase = SunshineStreamPhase.IDLE
        }
    }

    @Test fun manualRetryReplacesEveryStalledActivePhase() = runTest {
        val sql = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        LuminaDatabase.Schema.create(sql)
        val vault = CredentialVault(LuminaDatabase(sql))
        vault.saveSunshineIdentity("box", "Box", "test-identity")
        for (phase in listOf(SunshineStreamPhase.STREAMING, SunshineStreamPhase.CONNECTING, SunshineStreamPhase.WAITING_FOR_SURFACE)) {
            val backend = Backend(phase)
            val controller = SunshineStreamController()
            val orchestrator =
                SunshineSessionOrchestrator(Host(backgroundScope), backgroundScope, vault, controller, {
                    true
                }, { StreamQualityProfiles.Sharp4K }, backend)
            orchestrator.startSunshineStream().join()
            assertEquals(1, backend.starts)
            assertEquals(1, backend.stops)
            orchestrator.startStream(autoStart = true).join()
            assertEquals(1, backend.starts)
            orchestrator.close()
        }
        sql.close()
    }

    @Test fun stopDuringQualityLookupSupersedesThePendingStart() = runTest {
        val sql = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        LuminaDatabase.Schema.create(sql)
        val vault = CredentialVault(LuminaDatabase(sql))
        vault.saveSunshineIdentity("box", "Box", "test-identity")
        val quality = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val backend = Backend(SunshineStreamPhase.IDLE)
        val controller = SunshineStreamController()
        val orchestrator = SunshineSessionOrchestrator(Host(backgroundScope), backgroundScope, vault, controller, { true }, {
            entered.complete(Unit)
            quality.await()
            StreamQualityProfiles.Sharp4K
        }, backend)
        val start = orchestrator.startSunshineStream()
        entered.await()
        orchestrator.stopForDisconnect()
        quality.complete(Unit)
        start.join()
        runCurrent()
        assertEquals(0, backend.starts)
        orchestrator.close()
        sql.close()
    }
}
