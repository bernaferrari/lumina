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
    POINTER_INPUT("pointer_input"),
    KEYBOARD_INPUT("keyboard_input"),
    TOUCH_INPUT("touch_input"),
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
    }
}

/** Stable categories retained by callers without retaining an implementation exception. */
enum class SafeProtocolAdapterDiagnosticCode(val wireName: String) {
    AUTHENTICATION_FAILED("authentication_failed"),
    UNSUPPORTED_OPERATION("unsupported_operation"),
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
