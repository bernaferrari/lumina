package com.lumina.engine.sunshine

import com.lumina.engine.rust.FfiException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SunshineSessionDiagnosticsTest {
    @Test
    fun mapsStableCategoriesAndRecoveryActions() {
        assertDiagnostic(
            IllegalStateException("connection refused for https://user:password@example.invalid"),
            SunshineFailureContext.CONNECTION,
            SunshineSessionDiagnosticCode.ROUTE_REFUSED,
            SunshineSessionRecoveryAction.RETRY,
        )
        assertDiagnostic(
            IllegalStateException("network unreachable endpoint=10.0.0.8:47990"),
            SunshineFailureContext.CONNECTION,
            SunshineSessionDiagnosticCode.ROUTE_UNREACHABLE,
            SunshineSessionRecoveryAction.RECONNECT,
        )
        assertDiagnostic(
            FfiException("certificate trust failed for host 10.0.0.8", code = "CertificateMismatch"),
            SunshineFailureContext.CONNECTION,
            SunshineSessionDiagnosticCode.IDENTITY_UNTRUSTED,
            SunshineSessionRecoveryAction.REPAIR_PAIRING,
        )
        assertDiagnostic(
            FfiException("authentication failed credential=top-secret", code = "AuthFailed"),
            SunshineFailureContext.CONNECTION,
            SunshineSessionDiagnosticCode.IDENTITY_INVALID,
            SunshineSessionRecoveryAction.REPAIR_PAIRING,
        )
        assertDiagnostic(
            IllegalStateException("permission denied for input"),
            SunshineFailureContext.CONNECTION,
            SunshineSessionDiagnosticCode.PERMISSION_REQUIRED,
            SunshineSessionRecoveryAction.GRANT_PERMISSION,
        )
        assertDiagnostic(
            IllegalStateException("permission required by the host"),
            SunshineFailureContext.CONNECTION,
            SunshineSessionDiagnosticCode.PERMISSION_REQUIRED,
            SunshineSessionRecoveryAction.GRANT_PERMISSION,
        )
        assertDiagnostic(
            IllegalArgumentException("unsupported codec av1 at 192.168.1.20"),
            SunshineFailureContext.STREAM,
            SunshineSessionDiagnosticCode.DECODER_UNSUPPORTED,
            SunshineSessionRecoveryAction.RETRY,
        )
        assertDiagnostic(
            IllegalStateException("decoder failed while presenting frame"),
            SunshineFailureContext.STREAM,
            SunshineSessionDiagnosticCode.DECODER_FAILURE,
            SunshineSessionRecoveryAction.RETRY,
        )
        assertDiagnostic(
            IllegalStateException("socket timeout for https://user:secret@example.invalid"),
            SunshineFailureContext.CONNECTION,
            SunshineSessionDiagnosticCode.TIMEOUT,
            SunshineSessionRecoveryAction.RETRY,
        )
        assertDiagnostic(
            SunshineHostBusyException(),
            SunshineFailureContext.CONNECTION,
            SunshineSessionDiagnosticCode.HOST_BUSY,
            SunshineSessionRecoveryAction.RECONNECT,
        )
        assertDiagnostic(
            IllegalStateException("native input queue failed: token=top-secret"),
            SunshineFailureContext.INPUT,
            SunshineSessionDiagnosticCode.INPUT_FAILURE,
            SunshineSessionRecoveryAction.RECONNECT,
        )
    }

    @Test
    fun unknownFailureIsGenericAndRedacted() {
        val raw = "unexpected payload opaque=top-secret endpoint=https://user:pass@example.invalid"
        val diagnostic = sunshineSessionDiagnostic(IllegalStateException(raw))

        assertEquals(SunshineSessionDiagnosticCode.UNKNOWN, diagnostic.code)
        assertEquals(SunshineSessionDiagnosticCategory.UNKNOWN, diagnostic.category)
        assertEquals(SunshineSessionRecoveryAction.RETRY, diagnostic.recoveryAction)
        assertFalse(diagnostic.userMessage.contains("top-secret"))
        assertFalse(diagnostic.userMessage.contains("example.invalid"))
        assertFalse(diagnostic.toString().contains("top-secret"))
        assertFalse(diagnostic.toString().contains("example.invalid"))
    }

    @Test
    fun iosVideoStallUsesItsTypedDomainBeforePresentationHints() {
        assertDiagnostic(
            FfiException("Present Sunshine: private native detail", code = "LuminaSunshine.VideoStalled"),
            SunshineFailureContext.STREAM,
            SunshineSessionDiagnosticCode.VIDEO_STALLED,
            SunshineSessionRecoveryAction.RETRY,
        )
    }

    @Test
    fun explicitFailureCodeRemainsStableWithoutPayload() {
        val diagnostic = sunshineSessionDiagnostic(
            SunshineSessionFailure(SunshineSessionDiagnosticCode.PERMISSION_REQUIRED),
        )

        assertEquals("permission_required", diagnostic.code.wireName)
        assertEquals("permission", diagnostic.category.wireName)
        assertEquals("grant_permission", diagnostic.recoveryAction.wireName)
        assertEquals("permission_required", diagnostic.recoveryState.wireName)
        assertTrue(diagnostic.userMessage.isNotBlank())
    }

    @Test
    fun unsupportedPlatformCapabilityMapsToStableRedactedFailure() {
        val error = SunshineUnsupportedCapabilityException(
            capability = SunshinePlaybackCapability.AUDIO,
            platform = "ios",
            operation = "native Sunshine audio session",
        )
        val diagnostic = sunshineSessionDiagnostic(error)

        assertEquals(SunshineSessionDiagnosticCode.UNSUPPORTED_CAPABILITY, diagnostic.code)
        assertEquals(SunshineSessionDiagnosticCategory.CAPABILITY, diagnostic.category)
        assertEquals(SunshineSessionRecoveryAction.NONE, diagnostic.recoveryAction)
        assertEquals(SunshineSessionRecoveryState.NONE, diagnostic.recoveryState)
        assertFalse(diagnostic.userMessage.contains("ios"))
        assertFalse(diagnostic.userMessage.contains("audio"))
    }

    private fun assertDiagnostic(
        error: Throwable,
        context: SunshineFailureContext,
        code: SunshineSessionDiagnosticCode,
        action: SunshineSessionRecoveryAction,
    ) {
        val diagnostic = sunshineSessionDiagnostic(error, context)
        assertEquals(code, diagnostic.code)
        assertEquals(code.category, diagnostic.category)
        assertEquals(action, diagnostic.recoveryAction)
        assertTrue(diagnostic.userMessage.isNotBlank())
    }
}
