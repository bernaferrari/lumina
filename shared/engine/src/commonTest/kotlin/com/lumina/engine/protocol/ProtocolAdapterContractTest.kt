package com.lumina.engine.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ProtocolAdapterContractTest {
    @Test
    fun browser_rdp_and_vnc_profiles_are_explicit_and_conservative() {
        val profiles = listOf(
            ProtocolAdapterContract.browser(),
            ProtocolAdapterContract.rdp(),
            ProtocolAdapterContract.vnc(),
        )

        profiles.forEach { contract ->
            assertTrue(contract.supportedOperations.isNotEmpty())
            assertFalse(contract.supports(ProtocolAdapterOperation.AUDIO_SEND))
            assertFalse(contract.supports(ProtocolAdapterOperation.AUDIO_RECEIVE))
            assertFalse(contract.supports(ProtocolAdapterOperation.FILE_UPLOAD))
            assertFalse(contract.supports(ProtocolAdapterOperation.FILE_DOWNLOAD))
        }

        assertTrue(ProtocolAdapterContract.browser().supports(ProtocolAdapterOperation.TOUCH_INPUT))
        assertTrue(ProtocolAdapterContract.rdp().supports(ProtocolAdapterOperation.MONITOR_SELECT))
        assertTrue(ProtocolAdapterContract.vnc().supports(ProtocolAdapterOperation.CLIPBOARD_TEXT))
        assertTrue(ProtocolAdapterContract.rdp().supports(ProtocolAdapterOperation.CLIPBOARD_IMAGE))
        assertFalse(ProtocolAdapterContract.vnc().supports(ProtocolAdapterOperation.CLIPBOARD_IMAGE))
    }

    @Test
    fun unsupported_operation_is_rejected_before_action_and_cannot_appear_successful() {
        val contract = ProtocolAdapterContract.vnc()
        var invoked = false

        val executed = kotlinx.coroutines.runBlocking {
            contract.execute(ProtocolAdapterOperation.AUDIO_RECEIVE) {
                invoked = true
                Unit
            }
        }
        val validated = contract.validateResult(
            ProtocolAdapterOperation.FILE_DOWNLOAD,
            Result.success("pretend-success"),
        )

        assertFalse(invoked)
        assertIs<UnsupportedProtocolOperation>(executed.exceptionOrNull())
        assertIs<UnsupportedProtocolOperation>(validated.exceptionOrNull())
        assertEquals("vnc does not support audio_receive", executed.exceptionOrNull()?.message)
        assertEquals("vnc does not support file_download", validated.exceptionOrNull()?.message)
    }

    @Test
    fun supported_operation_preserves_success_and_failure() {
        val contract = ProtocolAdapterContract.rdp()

        val success = kotlinx.coroutines.runBlocking {
            contract.execute(ProtocolAdapterOperation.TEXT_INPUT) { "accepted" }
        }
        val failure = contract.validateResult(
            ProtocolAdapterOperation.MONITOR_LIST,
            Result.failure<Unit>(IllegalStateException("monitor backend stopped")),
        )

        assertEquals("accepted", success.getOrThrow())
        assertEquals("monitor backend stopped", failure.exceptionOrNull()?.message)
    }

    @Test
    fun operation_state_keeps_support_connection_and_permission_distinct() {
        val contract = ProtocolAdapterContract.native()

        assertEquals(
            ProtocolOperationState.AVAILABLE,
            contract.state(ProtocolAdapterOperation.TEXT_INPUT),
        )
        assertEquals(
            ProtocolOperationState.UNAVAILABLE,
            contract.state(ProtocolAdapterOperation.TEXT_INPUT, connected = false),
        )
        assertEquals(
            ProtocolOperationState.DENIED,
            contract.state(ProtocolAdapterOperation.TEXT_INPUT, permissionGranted = false),
        )
        assertEquals(
            ProtocolOperationState.UNSUPPORTED,
            contract.state(ProtocolAdapterOperation.PERMISSION_REQUEST),
        )
    }

    @Test
    fun native_and_webrtc_contracts_do_not_advertise_permission_messages() {
        assertTrue(ProtocolAdapterContract.native().supports(ProtocolAdapterOperation.REMOTE_DIRECTORY_UPLOAD))
        assertFalse(ProtocolAdapterContract.webrtc().supports(ProtocolAdapterOperation.REMOTE_DIRECTORY_UPLOAD))
        listOf(ProtocolAdapterContract.native(), ProtocolAdapterContract.webrtc()).forEach { contract ->
            assertFalse(contract.supports(ProtocolAdapterOperation.CURTAIN))
            assertFalse(contract.supports(ProtocolAdapterOperation.PERMISSION_REQUEST))
            assertFalse(contract.supports(ProtocolAdapterOperation.PERMISSION_RESPONSE))
        }
    }

    @Test
    fun authentication_diagnostic_redacts_credentials_and_endpoint_data() {
        val raw =
            "RDP authentication failed endpoint=rdp://alice:super-secret@example.invalid:3389 " +
                "username=alice password=super-secret token=private-token"
        val diagnostic = ProtocolAdapterContract.rdp().diagnostic(
            operation = ProtocolAdapterOperation.CLIPBOARD_TEXT,
            error = IllegalStateException(raw),
        )

        assertEquals(SafeProtocolAdapterDiagnosticCode.AUTHENTICATION_FAILED, diagnostic.code)
        assertEquals(ProtocolAdapterOperation.CLIPBOARD_TEXT, diagnostic.operation)
        assertTrue(diagnostic.userMessage.contains("credentials"))
        assertFalse(diagnostic.toString().contains("super-secret"))
        assertFalse(diagnostic.toString().contains("example.invalid"))
        assertFalse(diagnostic.toString().contains("private-token"))
        assertFalse(diagnostic.userMessage.contains("example.invalid"))
    }

    @Test
    fun unsupported_diagnostic_is_safe_even_when_exception_contains_endpoint() {
        val diagnostic = safeProtocolAdapterDiagnostic(
            adapter = ProtocolAdapterKind.BROWSER,
            operation = ProtocolAdapterOperation.FILE_UPLOAD,
            error = UnsupportedProtocolOperation(
                "browser does not support file_upload endpoint=https://user:pass@example.invalid",
            ),
        )

        assertEquals(SafeProtocolAdapterDiagnosticCode.UNSUPPORTED_OPERATION, diagnostic.code)
        assertFalse(diagnostic.toString().contains("example.invalid"))
        assertFalse(diagnostic.userMessage.contains("https"))
    }

    @Test
    fun typed_denied_and_unavailable_failures_keep_diagnostics_typed() {
        val denied = safeProtocolAdapterDiagnostic(
            adapter = ProtocolAdapterKind.NATIVE,
            operation = ProtocolAdapterOperation.CURTAIN,
            error = DeniedProtocolOperation("host rejected curtain"),
        )
        val unavailable = safeProtocolAdapterDiagnostic(
            adapter = ProtocolAdapterKind.NATIVE,
            operation = ProtocolAdapterOperation.CURTAIN,
            error = UnavailableProtocolOperation("not connected"),
        )

        assertEquals(SafeProtocolAdapterDiagnosticCode.DENIED, denied.code)
        assertEquals(SafeProtocolAdapterDiagnosticCode.UNAVAILABLE, unavailable.code)
    }
}
