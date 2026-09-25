package com.lumina.connectivity.onboarding

import com.lumina.connectivity.pairing.AddComputerPairingGateway
import com.lumina.connectivity.pairing.PairingPreview
import com.lumina.domain.model.DeviceTrustPermission
import com.lumina.domain.model.Platform
import com.lumina.domain.model.RemoteHost
import com.lumina.engine.sunshine.SunshineSessionDiagnostic
import com.lumina.engine.sunshine.SunshineSessionDiagnosticCode
import com.lumina.engine.sunshine.SunshineSessionFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AddComputerJourneyTest {
    @Test
    fun journeySeparatesControlFromOptionalVideoAndCompletes() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val actions = FakeActions()
        val journey = AddComputerJourney(
            pairing = FakePairingGateway(),
            prerequisites = AddComputerPrerequisiteProbe { AddComputerPrerequisiteResult.Ready },
            actions = actions,
            classifier = SunshineAddComputerFailureClassifier(),
            scope = scope,
        )

        journey.start(AddComputerJourneyRequest("opaque-invitation", enableOptionalVideo = true)).join()

        val success = assertIs<AddComputerJourneyState.Success>(journey.state.value)
        assertTrue(success.videoEnabled)
        assertTrue(actions.identityConfirmed)
        assertTrue(actions.scopeConfirmed)
        assertTrue(actions.firstActionPerformed)
        assertTrue(actions.videoPaired)
        scope.cancel()
    }

    @Test
    fun missingHostIsAnActionablePrerequisiteFailure() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val journey = AddComputerJourney(
            pairing = FakePairingGateway(),
            prerequisites = AddComputerPrerequisiteProbe {
                AddComputerPrerequisiteResult.Blocked(
                    AddComputerDiagnostic(AddComputerDiagnosticCode.HOST_INSTALL_REQUIRED),
                )
            },
            actions = FakeActions(),
            classifier = SunshineAddComputerFailureClassifier(),
            scope = scope,
        )

        journey.start(AddComputerJourneyRequest("opaque-invitation")).join()

        val failure = assertIs<AddComputerJourneyState.Failed>(journey.state.value)
        assertEquals(AddComputerJourneyStep.PREREQUISITE, failure.failedStep)
        assertEquals(AddComputerDiagnosticCode.HOST_INSTALL_REQUIRED, failure.diagnostic.code)
        assertEquals(AddComputerRecoveryAction.INSTALL_HOST, failure.diagnostic.recoveryAction)
        assertFalse(failure.diagnostic.safeMessage.contains("opaque-invitation"))
        scope.cancel()
    }

    @Test
    fun engineInputDiagnosticBecomesFirstActionFailureWithoutRawDetails() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val actions = FakeActions(
            firstActionResult = Result.failure(
                SunshineSessionFailure(SunshineSessionDiagnosticCode.INPUT_FAILURE),
            ),
        )
        val journey = AddComputerJourney(
            pairing = FakePairingGateway(),
            prerequisites = AddComputerPrerequisiteProbe { AddComputerPrerequisiteResult.Ready },
            actions = actions,
            classifier = SunshineAddComputerFailureClassifier(),
            scope = scope,
        )

        journey.start(AddComputerJourneyRequest("lumina://host?data=secret-endpoint")).join()

        val failure = assertIs<AddComputerJourneyState.Failed>(journey.state.value)
        assertEquals(AddComputerJourneyStep.FIRST_ACTION, failure.failedStep)
        assertEquals(AddComputerDiagnosticCode.FIRST_ACTION_FAILED, failure.diagnostic.code)
        assertFalse(failure.diagnostic.toString().contains("secret-endpoint"))
        assertFalse(failure.diagnostic.safeMessage.contains("secret-endpoint"))
        scope.cancel()
    }

    @Test
    fun optionalVideoFailureOffersControlOnlyRecovery() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val actions = FakeActions(
            videoResult = Result.failure(
                SunshineSessionFailure(SunshineSessionDiagnosticCode.DECODER_UNSUPPORTED),
            ),
        )
        val journey = AddComputerJourney(
            pairing = FakePairingGateway(),
            prerequisites = AddComputerPrerequisiteProbe { AddComputerPrerequisiteResult.Ready },
            actions = actions,
            classifier = SunshineAddComputerFailureClassifier(),
            scope = scope,
        )

        journey.start(AddComputerJourneyRequest("opaque-invitation", enableOptionalVideo = true)).join()

        val failure = assertIs<AddComputerJourneyState.Failed>(journey.state.value)
        assertEquals(AddComputerJourneyStep.OPTIONAL_VIDEO, failure.failedStep)
        assertEquals(AddComputerDiagnosticCode.VIDEO_UNAVAILABLE, failure.diagnostic.code)
        assertEquals(AddComputerRecoveryAction.CONTINUE_WITHOUT_VIDEO, failure.diagnostic.recoveryAction)
        scope.cancel()
    }

    @Test
    fun cancellationIsExplicitAndDoesNotClaimACommittedComputer() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val importStarted = CompletableDeferred<Unit>()
        val releaseImport = CompletableDeferred<Result<RemoteHost>>()
        val journey = AddComputerJourney(
            pairing = FakePairingGateway(
                imported = {
                    importStarted.complete(Unit)
                    releaseImport.await()
                },
            ),
            prerequisites = AddComputerPrerequisiteProbe { AddComputerPrerequisiteResult.Ready },
            actions = FakeActions(),
            classifier = SunshineAddComputerFailureClassifier(),
            scope = scope,
        )

        val job = journey.start(AddComputerJourneyRequest("opaque-invitation"))
        withTimeout(2_000) {
            importStarted.await()
            while (journey.state.value != AddComputerJourneyState.InProgress(AddComputerJourneyStep.SCOPE)) {
                yield()
            }
        }
        job.cancelAndJoin()

        val cancelled = assertIs<AddComputerJourneyState.Cancelled>(journey.state.value)
        assertEquals(AddComputerJourneyStep.SCOPE, cancelled.interruptedStep)
        assertFalse(cancelled.computerAdded)
        scope.cancel()
    }

    @Test
    fun sunshineDiagnosticMappingIsFixedAndDoesNotCarryEndpointOrCredential() {
        val diagnostic = addComputerDiagnosticFromSunshine(
            SunshineSessionDiagnostic(SunshineSessionDiagnosticCode.IDENTITY_INVALID),
        )

        assertEquals(AddComputerDiagnosticCode.IDENTITY_PAIRING_REQUIRED, diagnostic.code)
        assertEquals(AddComputerJourneyStep.IDENTITY, diagnostic.resumeAt)
        assertFalse(diagnostic.toString().contains("example.invalid"))
        assertFalse(diagnostic.toString().contains("top-secret"))
    }

    private class FakePairingGateway(private val imported: suspend () -> Result<RemoteHost> = { Result.success(testHost) }) :
        AddComputerPairingGateway {
        override fun previewPairing(raw: String): Result<PairingPreview> = Result.success(
            PairingPreview(
                name = "Test computer",
                address = "192.0.2.10:4433",
                certificateFingerprint = "fingerprint",
                hasCredential = true,
                deviceId = "device-1",
                permissions = setOf(DeviceTrustPermission.VIEW, DeviceTrustPermission.INPUT),
            ),
        )

        override suspend fun importPairing(raw: String): Result<RemoteHost> = imported()
    }

    private class FakeActions(
        private val firstActionResult: Result<Unit> = Result.success(Unit),
        private val videoResult: Result<Unit> = Result.success(Unit),
    ) : AddComputerJourneyActions {
        var identityConfirmed = false
        var scopeConfirmed = false
        var firstActionPerformed = false
        var videoPaired = false

        override suspend fun confirmIdentity(preview: PairingPreview): Boolean {
            identityConfirmed = true
            return true
        }

        override suspend fun confirmScope(preview: PairingPreview): Boolean {
            scopeConfirmed = true
            return true
        }

        override suspend fun performFirstSemanticAction(host: RemoteHost): Result<Unit> {
            firstActionPerformed = true
            return firstActionResult
        }

        override suspend fun pairOptionalVideo(host: RemoteHost): Result<Unit> {
            videoPaired = true
            return videoResult
        }
    }

    private companion object {
        val testHost = RemoteHost(
            id = "host-1",
            displayName = "Test computer",
            platform = Platform.LINUX,
        )
    }
}
