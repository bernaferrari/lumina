package com.luminaflex.connectivity.onboarding

import com.luminaflex.connectivity.pairing.AddComputerPairingGateway
import com.luminaflex.connectivity.pairing.PairingPreview
import com.luminaflex.domain.model.RemoteHost
import com.luminaflex.engine.sunshine.SunshineFailureContext
import com.luminaflex.engine.sunshine.SunshineSessionDiagnostic
import com.luminaflex.engine.sunshine.SunshineSessionDiagnosticCode
import com.luminaflex.engine.sunshine.sunshineSessionDiagnostic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** The bounded steps exposed by the Add Computer journey. */
enum class AddComputerJourneyStep {
    PREREQUISITE,
    IDENTITY,
    SCOPE,
    FIRST_ACTION,
    OPTIONAL_VIDEO,
    SUCCESS,
    CANCELLATION,
    ACTIONABLE_FAILURE,
}

/** A request contains the invitation only; it is never copied into observable state. */
data class AddComputerJourneyRequest(
    val pairingLink: String,
    val enableOptionalVideo: Boolean = false,
)

/** The result of a local prerequisite check. */
sealed interface AddComputerPrerequisiteResult {
    object Ready : AddComputerPrerequisiteResult

    data class Blocked(val diagnostic: AddComputerDiagnostic) : AddComputerPrerequisiteResult
}

fun interface AddComputerPrerequisiteProbe {
    suspend fun check(): AddComputerPrerequisiteResult
}

/**
 * User/transport actions that are already owned by the surrounding application.
 * The journey only sequences them and translates failures into safe diagnostics.
 */
interface AddComputerJourneyActions {
    suspend fun confirmIdentity(preview: PairingPreview): Boolean

    suspend fun confirmScope(preview: PairingPreview): Boolean

    suspend fun performFirstSemanticAction(host: RemoteHost): Result<Unit>

    suspend fun pairOptionalVideo(host: RemoteHost): Result<Unit>
}

/** Explicit, safe remediation choices for an Add Computer failure. */
enum class AddComputerRecoveryAction {
    INSTALL_HOST,
    RETRY_PREREQUISITE,
    CONFIRM_IDENTITY,
    REVIEW_SCOPE,
    RETRY_FIRST_ACTION,
    REPAIR_PAIRING,
    RETRY_CONNECTION,
    RETRY_VIDEO,
    CONTINUE_WITHOUT_VIDEO,
}

/** Stable codes. Messages are fixed so exception text can never enter diagnostics. */
enum class AddComputerDiagnosticCode(
    val recoveryAction: AddComputerRecoveryAction,
    val resumeAt: AddComputerJourneyStep,
    val safeMessage: String,
) {
    HOST_INSTALL_REQUIRED(
        recoveryAction = AddComputerRecoveryAction.INSTALL_HOST,
        resumeAt = AddComputerJourneyStep.PREREQUISITE,
        safeMessage = "Install and start the host before adding this computer.",
    ),
    PREREQUISITE_UNAVAILABLE(
        recoveryAction = AddComputerRecoveryAction.RETRY_PREREQUISITE,
        resumeAt = AddComputerJourneyStep.PREREQUISITE,
        safeMessage = "The computer prerequisites could not be checked. Retry the check.",
    ),
    INVITATION_INVALID(
        recoveryAction = AddComputerRecoveryAction.CONFIRM_IDENTITY,
        resumeAt = AddComputerJourneyStep.IDENTITY,
        safeMessage = "This invitation is invalid or has expired. Scan a new invitation.",
    ),
    IDENTITY_NOT_CONFIRMED(
        recoveryAction = AddComputerRecoveryAction.CONFIRM_IDENTITY,
        resumeAt = AddComputerJourneyStep.IDENTITY,
        safeMessage = "Confirm the computer identity before continuing.",
    ),
    IDENTITY_INVALID(
        recoveryAction = AddComputerRecoveryAction.REPAIR_PAIRING,
        resumeAt = AddComputerJourneyStep.IDENTITY,
        safeMessage = "The computer identity could not be verified. Pair it again.",
    ),
    SCOPE_NOT_CONFIRMED(
        recoveryAction = AddComputerRecoveryAction.REVIEW_SCOPE,
        resumeAt = AddComputerJourneyStep.SCOPE,
        safeMessage = "Choose the access required for this computer before continuing.",
    ),
    SCOPE_UNAVAILABLE(
        recoveryAction = AddComputerRecoveryAction.REVIEW_SCOPE,
        resumeAt = AddComputerJourneyStep.SCOPE,
        safeMessage = "The requested access is unavailable. Review the computer permissions.",
    ),
    FIRST_ACTION_FAILED(
        recoveryAction = AddComputerRecoveryAction.RETRY_FIRST_ACTION,
        resumeAt = AddComputerJourneyStep.FIRST_ACTION,
        safeMessage = "The first computer action did not complete. Retry it.",
    ),
    ROUTE_UNREACHABLE(
        recoveryAction = AddComputerRecoveryAction.RETRY_CONNECTION,
        resumeAt = AddComputerJourneyStep.IDENTITY,
        safeMessage = "The computer cannot be reached right now. Check the connection and retry.",
    ),
    IDENTITY_PAIRING_REQUIRED(
        recoveryAction = AddComputerRecoveryAction.REPAIR_PAIRING,
        resumeAt = AddComputerJourneyStep.IDENTITY,
        safeMessage = "The saved pairing is no longer valid. Pair the computer again.",
    ),
    PERMISSION_REQUIRED(
        recoveryAction = AddComputerRecoveryAction.REVIEW_SCOPE,
        resumeAt = AddComputerJourneyStep.SCOPE,
        safeMessage = "Permission is required to use this computer.",
    ),
    TIMEOUT(
        recoveryAction = AddComputerRecoveryAction.RETRY_CONNECTION,
        resumeAt = AddComputerJourneyStep.IDENTITY,
        safeMessage = "The computer took too long to respond. Retry the connection.",
    ),
    VIDEO_UNAVAILABLE(
        recoveryAction = AddComputerRecoveryAction.CONTINUE_WITHOUT_VIDEO,
        resumeAt = AddComputerJourneyStep.OPTIONAL_VIDEO,
        safeMessage = "Video is unavailable, but computer controls can continue without it.",
    ),
    VIDEO_PAIRING_FAILED(
        recoveryAction = AddComputerRecoveryAction.RETRY_VIDEO,
        resumeAt = AddComputerJourneyStep.OPTIONAL_VIDEO,
        safeMessage = "Live video could not be enabled. Retry or continue with controls only.",
    ),
    UNKNOWN(
        recoveryAction = AddComputerRecoveryAction.RETRY_CONNECTION,
        resumeAt = AddComputerJourneyStep.IDENTITY,
        safeMessage = "The computer could not be added. Retry the journey.",
    ),
}

data class AddComputerDiagnostic(
    val code: AddComputerDiagnosticCode,
) {
    val recoveryAction: AddComputerRecoveryAction get() = code.recoveryAction
    val resumeAt: AddComputerJourneyStep get() = code.resumeAt
    val safeMessage: String get() = code.safeMessage
}

private val ADD_COMPUTER_PROGRESS_STEPS = setOf(
    AddComputerJourneyStep.PREREQUISITE,
    AddComputerJourneyStep.IDENTITY,
    AddComputerJourneyStep.SCOPE,
    AddComputerJourneyStep.FIRST_ACTION,
    AddComputerJourneyStep.OPTIONAL_VIDEO,
)

sealed interface AddComputerJourneyState {
    val step: AddComputerJourneyStep

    object Idle : AddComputerJourneyState {
        override val step: AddComputerJourneyStep = AddComputerJourneyStep.PREREQUISITE
    }

    data class InProgress(override val step: AddComputerJourneyStep) : AddComputerJourneyState {
        init {
            require(step in ADD_COMPUTER_PROGRESS_STEPS) { "Terminal step cannot be in progress" }
        }
    }

    data class Success(
        val host: RemoteHost,
        val videoEnabled: Boolean,
    ) : AddComputerJourneyState {
        override val step: AddComputerJourneyStep = AddComputerJourneyStep.SUCCESS
    }

    data class Cancelled(
        val interruptedStep: AddComputerJourneyStep,
        /** True only when the complete pairing transaction already committed. */
        val computerAdded: Boolean,
    ) : AddComputerJourneyState {
        override val step: AddComputerJourneyStep = AddComputerJourneyStep.CANCELLATION
    }

    data class Failed(
        val failedStep: AddComputerJourneyStep,
        val diagnostic: AddComputerDiagnostic,
    ) : AddComputerJourneyState {
        init {
            require(failedStep in ADD_COMPUTER_PROGRESS_STEPS) { "Failure must identify an active step" }
            require(diagnostic.resumeAt == failedStep) {
                "Diagnostic recovery must return to the failed step"
            }
        }

        override val step: AddComputerJourneyStep = AddComputerJourneyStep.ACTIONABLE_FAILURE
    }

}

/**
 * Sequences the existing pairing transaction with the onboarding gates around it.
 *
 * A caller owns the CoroutineScope and may cancel the returned Job or call [cancel].
 * Cancellation is represented in [state] and then rethrown, so it never looks like
 * a successful or generic failure result to the caller. Pairing persistence remains
 * compensatable because it is delegated to [AddComputerPairingGateway].
 */
class AddComputerJourney(
    private val pairing: AddComputerPairingGateway,
    private val prerequisites: AddComputerPrerequisiteProbe,
    private val actions: AddComputerJourneyActions,
    private val scope: CoroutineScope,
) {
    private val mutableState = MutableStateFlow<AddComputerJourneyState>(AddComputerJourneyState.Idle)
    private var activeJob: Job? = null
    private var currentStep = AddComputerJourneyStep.PREREQUISITE
    private var computerAdded = false

    val state: StateFlow<AddComputerJourneyState> = mutableState.asStateFlow()

    fun start(request: AddComputerJourneyRequest): Job {
        check(activeJob?.isActive != true) { "An Add Computer journey is already running" }
        computerAdded = false
        currentStep = AddComputerJourneyStep.PREREQUISITE
        val job = scope.launch { run(request) }
        activeJob = job
        job.invokeOnCompletion {
            if (activeJob === job) activeJob = null
        }
        return job
    }

    fun cancel() {
        activeJob?.cancel()
    }

    private suspend fun run(request: AddComputerJourneyRequest) {
        try {
            advance(AddComputerJourneyStep.PREREQUISITE)
            when (val prerequisite = prerequisites.check()) {
                AddComputerPrerequisiteResult.Ready -> Unit
                is AddComputerPrerequisiteResult.Blocked -> {
                    fail(AddComputerJourneyStep.PREREQUISITE, prerequisite.diagnostic)
                    return
                }
            }

            advance(AddComputerJourneyStep.IDENTITY)
            val preview = pairing.previewPairing(request.pairingLink).getOrElse {
                fail(AddComputerJourneyStep.IDENTITY, diagnosticFor(it, AddComputerJourneyStep.IDENTITY))
                return
            }
            if (!actions.confirmIdentity(preview)) {
                fail(
                    AddComputerJourneyStep.IDENTITY,
                    AddComputerDiagnostic(AddComputerDiagnosticCode.IDENTITY_NOT_CONFIRMED),
                )
                return
            }

            advance(AddComputerJourneyStep.SCOPE)
            if (!actions.confirmScope(preview)) {
                fail(
                    AddComputerJourneyStep.SCOPE,
                    AddComputerDiagnostic(AddComputerDiagnosticCode.SCOPE_NOT_CONFIRMED),
                )
                return
            }
            val host = pairing.importPairing(request.pairingLink).getOrElse {
                throwIfCancellation(it)
                fail(AddComputerJourneyStep.SCOPE, diagnosticFor(it, AddComputerJourneyStep.SCOPE))
                return
            }
            computerAdded = true

            advance(AddComputerJourneyStep.FIRST_ACTION)
            actions.performFirstSemanticAction(host).getOrElse {
                throwIfCancellation(it)
                fail(AddComputerJourneyStep.FIRST_ACTION, diagnosticFor(it, AddComputerJourneyStep.FIRST_ACTION))
                return
            }

            var videoEnabled = false
            if (request.enableOptionalVideo) {
                advance(AddComputerJourneyStep.OPTIONAL_VIDEO)
                actions.pairOptionalVideo(host).getOrElse {
                    throwIfCancellation(it)
                    fail(AddComputerJourneyStep.OPTIONAL_VIDEO, diagnosticFor(it, AddComputerJourneyStep.OPTIONAL_VIDEO))
                    return
                }
                videoEnabled = true
            }

            mutableState.value = AddComputerJourneyState.Success(host, videoEnabled)
        } catch (cancelled: CancellationException) {
            mutableState.value = AddComputerJourneyState.Cancelled(currentStep, computerAdded)
            throw cancelled
        } catch (error: Throwable) {
            fail(currentStep, diagnosticFor(error, currentStep))
        }
    }

    private fun advance(step: AddComputerJourneyStep) {
        currentStep = step
        mutableState.value = AddComputerJourneyState.InProgress(step)
    }

    private fun fail(step: AddComputerJourneyStep, diagnostic: AddComputerDiagnostic) {
        mutableState.value = AddComputerJourneyState.Failed(step, normalizeDiagnostic(step, diagnostic))
    }
}

private fun throwIfCancellation(error: Throwable) {
    if (error is CancellationException) throw error
}

/** Converts an existing safe Sunshine diagnostic at the current journey step. */
fun addComputerDiagnosticFromSunshine(
    diagnostic: SunshineSessionDiagnostic,
): AddComputerDiagnostic = when (diagnostic.code) {
    SunshineSessionDiagnosticCode.ROUTE_UNREACHABLE,
    SunshineSessionDiagnosticCode.ROUTE_REFUSED,
    SunshineSessionDiagnosticCode.ROUTE_FAILURE,
    -> AddComputerDiagnostic(AddComputerDiagnosticCode.ROUTE_UNREACHABLE)

    SunshineSessionDiagnosticCode.IDENTITY_UNTRUSTED,
    SunshineSessionDiagnosticCode.IDENTITY_INVALID,
    -> AddComputerDiagnostic(AddComputerDiagnosticCode.IDENTITY_PAIRING_REQUIRED)

    SunshineSessionDiagnosticCode.PERMISSION_REQUIRED ->
        AddComputerDiagnostic(AddComputerDiagnosticCode.PERMISSION_REQUIRED)

    SunshineSessionDiagnosticCode.DECODER_UNSUPPORTED,
    SunshineSessionDiagnosticCode.DECODER_FAILURE,
    SunshineSessionDiagnosticCode.UNSUPPORTED_CAPABILITY,
    -> AddComputerDiagnostic(AddComputerDiagnosticCode.VIDEO_UNAVAILABLE)

    SunshineSessionDiagnosticCode.TIMEOUT,
    SunshineSessionDiagnosticCode.HOST_BUSY,
    -> AddComputerDiagnostic(AddComputerDiagnosticCode.TIMEOUT)

    SunshineSessionDiagnosticCode.INPUT_FAILURE ->
        AddComputerDiagnostic(AddComputerDiagnosticCode.FIRST_ACTION_FAILED)

    SunshineSessionDiagnosticCode.UNKNOWN -> AddComputerDiagnostic(AddComputerDiagnosticCode.UNKNOWN)
}

private fun diagnosticFor(error: Throwable, step: AddComputerJourneyStep): AddComputerDiagnostic {
    if (error is AddComputerJourneyFailure) return normalizeDiagnostic(step, error.diagnostic)
    val context = if (step == AddComputerJourneyStep.OPTIONAL_VIDEO) {
        SunshineFailureContext.STREAM
    } else {
        SunshineFailureContext.CONNECTION
    }
    val sunshine = sunshineSessionDiagnostic(error, context)
    return when {
        sunshine.code != SunshineSessionDiagnosticCode.UNKNOWN ->
            normalizeDiagnostic(step, addComputerDiagnosticFromSunshine(sunshine))
        step == AddComputerJourneyStep.IDENTITY -> AddComputerDiagnostic(AddComputerDiagnosticCode.INVITATION_INVALID)
        step == AddComputerJourneyStep.SCOPE -> AddComputerDiagnostic(AddComputerDiagnosticCode.SCOPE_UNAVAILABLE)
        step == AddComputerJourneyStep.FIRST_ACTION -> AddComputerDiagnostic(AddComputerDiagnosticCode.FIRST_ACTION_FAILED)
        step == AddComputerJourneyStep.OPTIONAL_VIDEO -> AddComputerDiagnostic(AddComputerDiagnosticCode.VIDEO_PAIRING_FAILED)
        step == AddComputerJourneyStep.PREREQUISITE -> AddComputerDiagnostic(AddComputerDiagnosticCode.PREREQUISITE_UNAVAILABLE)
        else -> AddComputerDiagnostic(AddComputerDiagnosticCode.UNKNOWN)
    }
}

private fun normalizeDiagnostic(
    step: AddComputerJourneyStep,
    diagnostic: AddComputerDiagnostic,
): AddComputerDiagnostic = if (diagnostic.resumeAt == step) {
    diagnostic
} else {
    AddComputerDiagnostic(
        when (step) {
            AddComputerJourneyStep.PREREQUISITE -> AddComputerDiagnosticCode.PREREQUISITE_UNAVAILABLE
            AddComputerJourneyStep.IDENTITY -> AddComputerDiagnosticCode.IDENTITY_INVALID
            AddComputerJourneyStep.SCOPE -> AddComputerDiagnosticCode.SCOPE_UNAVAILABLE
            AddComputerJourneyStep.FIRST_ACTION -> AddComputerDiagnosticCode.FIRST_ACTION_FAILED
            AddComputerJourneyStep.OPTIONAL_VIDEO -> AddComputerDiagnosticCode.VIDEO_PAIRING_FAILED
            AddComputerJourneyStep.SUCCESS,
            AddComputerJourneyStep.CANCELLATION,
            AddComputerJourneyStep.ACTIONABLE_FAILURE,
            -> AddComputerDiagnosticCode.UNKNOWN
        },
    )
}

/** A typed safe failure for an injected onboarding operation. */
class AddComputerJourneyFailure(
    val diagnostic: AddComputerDiagnostic,
) : Exception()
