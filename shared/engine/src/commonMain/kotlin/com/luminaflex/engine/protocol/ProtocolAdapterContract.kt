package com.luminaflex.engine.protocol

/**
 * The adapter families that have a deliberately explicit interoperability
 * contract. This is independent of the native transport implementation: a
 * browser gateway, RDP, and VNC may all expose different subsets of the same
 * viewer operations.
 */
enum class ProtocolAdapterKind(val wireName: String) {
    BROWSER("browser"),
    RDP("rdp"),
    VNC("vnc"),
    NATIVE("native"),
    WEBRTC("webrtc"),
}

/**
 * Atomic viewer operations. Keeping these separate prevents a broad flag such
 * as "clipboard" or "input" from accidentally advertising a feature that an
 * adapter only implements for one payload or input family.
 */
enum class ProtocolAdapterOperation(val wireName: String) {
    TEXT_INPUT("text_input"),
    CLIPBOARD_TEXT("clipboard_text"),
    CLIPBOARD_IMAGE("clipboard_image"),
    FILE_UPLOAD("file_upload"),
    FILE_DOWNLOAD("file_download"),
    AUDIO_SEND("audio_send"),
    AUDIO_RECEIVE("audio_receive"),
    MONITOR_LIST("monitor_list"),
    MONITOR_SELECT("monitor_select"),
    CURTAIN("curtain"),
    POWER_ACTION("power_action"),
    STREAM_CONFIGURATION("stream_configuration"),
    PERMISSION_REQUEST("permission_request"),
    PERMISSION_RESPONSE("permission_response"),
    REMOTE_DIRECTORY_LIST("remote_directory_list"),
    REMOTE_FILE_DOWNLOAD("remote_file_download"),
    REMOTE_DIRECTORY_UPLOAD("remote_directory_upload"),
    COLLABORATOR_CURSOR("collaborator_cursor"),
    POINTER_INPUT("pointer_input"),
    KEYBOARD_INPUT("keyboard_input"),
    TOUCH_INPUT("touch_input"),
}

/** State visible to a caller before it attempts a protocol operation. */
enum class ProtocolOperationState {
    AVAILABLE,
    UNSUPPORTED,
    DENIED,
    UNAVAILABLE,
}

/**
 * A safe, explicit capability set for one protocol adapter.
 *
 * The set is intentionally caller-supplied: optional sidecars (for example an
 * RDP SFTP channel) must be negotiated before they add file operations. The
 * conservative presets below describe the base adapter and do not infer
 * support from a transport name alone.
 */
data class ProtocolAdapterContract(
    val adapter: ProtocolAdapterKind,
    val supportedOperations: Set<ProtocolAdapterOperation>,
) {
    fun supports(operation: ProtocolAdapterOperation): Boolean = operation in supportedOperations

    /**
     * Resolve capability separately from session state and permission policy.
     * This keeps an unsupported operation distinct from a supported operation
     * that is currently disconnected or denied.
     */
    fun state(
        operation: ProtocolAdapterOperation,
        connected: Boolean = true,
        permissionGranted: Boolean = true,
    ): ProtocolOperationState = when {
        !supports(operation) -> ProtocolOperationState.UNSUPPORTED
        !connected -> ProtocolOperationState.UNAVAILABLE
        !permissionGranted -> ProtocolOperationState.DENIED
        else -> ProtocolOperationState.AVAILABLE
    }

    /** Validate before invoking an adapter operation. */
    fun validate(operation: ProtocolAdapterOperation): Result<Unit> =
        if (supports(operation)) {
            Result.success(Unit)
        } else {
            Result.failure(unsupportedFailure(operation))
        }

    /**
     * Execute only an advertised operation. Unsupported operations are rejected
     * before the callback runs, so a stub or accidental success cannot leak
     * through as a successful user action.
     */
    suspend fun <T> execute(
        operation: ProtocolAdapterOperation,
        action: suspend () -> T,
    ): Result<T> {
        if (!supports(operation)) return Result.failure(unsupportedFailure(operation))
        return try {
            Result.success(action())
        } catch (error: Throwable) {
            Result.failure(error)
        }
    }

    /**
     * Apply the same fail-closed rule to an adapter result produced elsewhere.
     * This is useful at boundaries where the underlying engine already owns
     * the call but the result still needs contract validation.
     */
    fun <T> validateResult(
        operation: ProtocolAdapterOperation,
        result: Result<T>,
    ): Result<T> = if (supports(operation)) result else Result.failure(unsupportedFailure(operation))

    /** Convert an implementation failure into a diagnostic with no payload. */
    fun diagnostic(
        operation: ProtocolAdapterOperation? = null,
        error: Throwable,
    ): SafeProtocolAdapterDiagnostic = safeProtocolAdapterDiagnostic(adapter, operation, error)

    private fun unsupportedFailure(operation: ProtocolAdapterOperation): UnsupportedProtocolOperation =
        UnsupportedProtocolOperation(
            "${adapter.wireName} does not support ${operation.wireName}",
        )

    companion object {
        /** Base browser contract: canvas input and text clipboard only. */
        fun browser(): ProtocolAdapterContract = ProtocolAdapterContract(
            adapter = ProtocolAdapterKind.BROWSER,
            supportedOperations = setOf(
                ProtocolAdapterOperation.TEXT_INPUT,
                ProtocolAdapterOperation.CLIPBOARD_TEXT,
                ProtocolAdapterOperation.POINTER_INPUT,
                ProtocolAdapterOperation.KEYBOARD_INPUT,
                ProtocolAdapterOperation.TOUCH_INPUT,
            ),
        )

        /** Base RDP contract; audio and file operations require separate support. */
        fun rdp(): ProtocolAdapterContract = ProtocolAdapterContract(
            adapter = ProtocolAdapterKind.RDP,
            supportedOperations = setOf(
                ProtocolAdapterOperation.TEXT_INPUT,
                ProtocolAdapterOperation.CLIPBOARD_TEXT,
                ProtocolAdapterOperation.CLIPBOARD_IMAGE,
                ProtocolAdapterOperation.MONITOR_LIST,
                ProtocolAdapterOperation.MONITOR_SELECT,
                ProtocolAdapterOperation.POINTER_INPUT,
                ProtocolAdapterOperation.KEYBOARD_INPUT,
                ProtocolAdapterOperation.TOUCH_INPUT,
            ),
        )

        /** Base VNC contract; image/file/audio support is not implied. */
        fun vnc(): ProtocolAdapterContract = ProtocolAdapterContract(
            adapter = ProtocolAdapterKind.VNC,
            supportedOperations = setOf(
                ProtocolAdapterOperation.TEXT_INPUT,
                ProtocolAdapterOperation.CLIPBOARD_TEXT,
                ProtocolAdapterOperation.MONITOR_LIST,
                ProtocolAdapterOperation.MONITOR_SELECT,
                ProtocolAdapterOperation.POINTER_INPUT,
                ProtocolAdapterOperation.KEYBOARD_INPUT,
                ProtocolAdapterOperation.TOUCH_INPUT,
            ),
        )

        /** Direct Lumina QUIC/MoQ viewer capabilities. Permission messages are not negotiated yet. */
        fun native(): ProtocolAdapterContract = ProtocolAdapterContract(
            adapter = ProtocolAdapterKind.NATIVE,
            supportedOperations = setOf(
                ProtocolAdapterOperation.TEXT_INPUT,
                ProtocolAdapterOperation.CLIPBOARD_TEXT,
                ProtocolAdapterOperation.CLIPBOARD_IMAGE,
                ProtocolAdapterOperation.FILE_UPLOAD,
                ProtocolAdapterOperation.FILE_DOWNLOAD,
                ProtocolAdapterOperation.AUDIO_SEND,
                ProtocolAdapterOperation.AUDIO_RECEIVE,
                ProtocolAdapterOperation.MONITOR_LIST,
                ProtocolAdapterOperation.MONITOR_SELECT,
                ProtocolAdapterOperation.CURTAIN,
                ProtocolAdapterOperation.POWER_ACTION,
                ProtocolAdapterOperation.STREAM_CONFIGURATION,
                ProtocolAdapterOperation.REMOTE_DIRECTORY_LIST,
                ProtocolAdapterOperation.REMOTE_FILE_DOWNLOAD,
                ProtocolAdapterOperation.REMOTE_DIRECTORY_UPLOAD,
                ProtocolAdapterOperation.COLLABORATOR_CURSOR,
                ProtocolAdapterOperation.POINTER_INPUT,
                ProtocolAdapterOperation.KEYBOARD_INPUT,
                ProtocolAdapterOperation.TOUCH_INPUT,
            ),
        )

        /** WebRTC exposes native control operations but not the native remote-finder extensions. */
        fun webrtc(): ProtocolAdapterContract = ProtocolAdapterContract(
            adapter = ProtocolAdapterKind.WEBRTC,
            supportedOperations = native().supportedOperations - setOf(
                ProtocolAdapterOperation.REMOTE_DIRECTORY_LIST,
                ProtocolAdapterOperation.REMOTE_FILE_DOWNLOAD,
                ProtocolAdapterOperation.REMOTE_DIRECTORY_UPLOAD,
            ),
        )
    }
}

/** Stable categories retained by callers without retaining an implementation exception. */
enum class SafeProtocolAdapterDiagnosticCode(val wireName: String) {
    AUTHENTICATION_FAILED("authentication_failed"),
    UNSUPPORTED_OPERATION("unsupported_operation"),
    DENIED("denied"),
    UNAVAILABLE("unavailable"),
    CONNECTION_FAILED("connection_failed"),
    OPERATION_FAILED("operation_failed"),
}

/**
 * Safe adapter failure data. It deliberately has no endpoint, username,
 * password, token, certificate, or exception field, so its string form is
 * suitable for logs and observable UI state.
 */
data class SafeProtocolAdapterDiagnostic(
    val adapter: ProtocolAdapterKind,
    val code: SafeProtocolAdapterDiagnosticCode,
    val operation: ProtocolAdapterOperation? = null,
) {
    val userMessage: String
        get() = when (code) {
            SafeProtocolAdapterDiagnosticCode.AUTHENTICATION_FAILED ->
                "The ${adapter.wireName} credentials were rejected. Check the saved credentials and try again."
            SafeProtocolAdapterDiagnosticCode.UNSUPPORTED_OPERATION ->
                "This ${adapter.wireName} operation is not supported."
            SafeProtocolAdapterDiagnosticCode.DENIED ->
                "The ${adapter.wireName} operation was denied."
            SafeProtocolAdapterDiagnosticCode.UNAVAILABLE ->
                "The ${adapter.wireName} operation is unavailable right now."
            SafeProtocolAdapterDiagnosticCode.CONNECTION_FAILED ->
                "The ${adapter.wireName} connection failed. Try again."
            SafeProtocolAdapterDiagnosticCode.OPERATION_FAILED ->
                "The ${adapter.wireName} operation failed. Try again."
        }
}

/**
 * Classify an implementation error using private hints only. Raw exception
 * text is never copied to the returned value, including for authentication
 * errors that often contain an endpoint or credential in their message.
 */
fun safeProtocolAdapterDiagnostic(
    adapter: ProtocolAdapterKind,
    operation: ProtocolAdapterOperation? = null,
    error: Throwable,
): SafeProtocolAdapterDiagnostic {
    if (error is UnsupportedProtocolOperation) {
        return SafeProtocolAdapterDiagnostic(
            adapter = adapter,
            code = SafeProtocolAdapterDiagnosticCode.UNSUPPORTED_OPERATION,
            operation = operation,
        )
    }
    if (error is DeniedProtocolOperation) {
        return SafeProtocolAdapterDiagnostic(
            adapter = adapter,
            code = SafeProtocolAdapterDiagnosticCode.DENIED,
            operation = operation,
        )
    }
    if (error is UnavailableProtocolOperation) {
        return SafeProtocolAdapterDiagnostic(
            adapter = adapter,
            code = SafeProtocolAdapterDiagnosticCode.UNAVAILABLE,
            operation = operation,
        )
    }

    val hint = error.message.orEmpty().lowercase()
    val code = when {
        containsAny(
            hint,
            "authentication",
            "auth failed",
            "unauthorized",
            "forbidden",
            "credential",
            "password",
            "token",
        ) -> SafeProtocolAdapterDiagnosticCode.AUTHENTICATION_FAILED
        containsAny(
            hint,
            "connect",
            "connection",
            "network",
            "endpoint",
            "socket",
            "timeout",
            "unreachable",
        ) -> SafeProtocolAdapterDiagnosticCode.CONNECTION_FAILED
        else -> SafeProtocolAdapterDiagnosticCode.OPERATION_FAILED
    }
    return SafeProtocolAdapterDiagnostic(adapter = adapter, code = code, operation = operation)
}

private fun containsAny(value: String, vararg terms: String): Boolean = terms.any(value::contains)
