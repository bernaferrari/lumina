package com.lumina.connectivity.onboarding

import com.lumina.engine.sunshine.SunshineFailureContext
import com.lumina.engine.sunshine.SunshineSessionDiagnostic
import com.lumina.engine.sunshine.SunshineSessionDiagnosticCode
import com.lumina.engine.sunshine.sunshineSessionDiagnostic

/**
 * Adapter over the engine's safe Sunshine diagnostics, so [AddComputerJourney]
 * itself never imports engine types. This file (like the Rust discovery
 * adapters) is the sanctioned seam into `com.lumina.engine`.
 */
class SunshineAddComputerFailureClassifier : AddComputerFailureClassifier {
    override fun classify(error: Throwable, optionalVideo: Boolean): AddComputerDiagnostic? {
        val context = if (optionalVideo) {
            SunshineFailureContext.STREAM
        } else {
            SunshineFailureContext.CONNECTION
        }
        val sunshine = sunshineSessionDiagnostic(error, context)
        return if (sunshine.code == SunshineSessionDiagnosticCode.UNKNOWN) null else addComputerDiagnosticFromSunshine(sunshine)
    }
}

/** Converts an existing safe Sunshine diagnostic at the current journey step. */
fun addComputerDiagnosticFromSunshine(diagnostic: SunshineSessionDiagnostic): AddComputerDiagnostic = when (diagnostic.code) {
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
    SunshineSessionDiagnosticCode.VIDEO_STALLED,
    SunshineSessionDiagnosticCode.HOST_BUSY,
    -> AddComputerDiagnostic(AddComputerDiagnosticCode.TIMEOUT)

    SunshineSessionDiagnosticCode.INPUT_FAILURE ->
        AddComputerDiagnostic(AddComputerDiagnosticCode.FIRST_ACTION_FAILED)

    SunshineSessionDiagnosticCode.UNKNOWN -> AddComputerDiagnostic(AddComputerDiagnosticCode.UNKNOWN)
}
