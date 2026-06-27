package com.luminaflex.ui.viewmodel.session

import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.engine.rust.RustBridgeErrorMapping

/**
 * Pure session lifecycle rules — reconnect policy + recording toast copy.
 *
 * Extracted from [SessionConnectCoordinator] / [SessionMediaServices] so the
 * contracts are unit-testable without DI (mirrors the [SessionInputMath] pattern).
 * The coordinators delegate here; do not duplicate this logic elsewhere.
 */
object SessionLifecyclePolicy {
    /** Auto-reconnect only when the user opted in AND the failure looks transient. */
    fun shouldAutoReconnect(config: LuminaConfig, message: String): Boolean =
        config.app.autoReconnectSessions && RustBridgeErrorMapping.isReconnectableFailure(message)

    /**
     * Recording toast copy. [exportedPath] (final render) takes precedence over
     * the raw [path]; a missing [starting] with neither yields "Recording stopped".
     */
    fun recordingToastMessage(
        partialRecording: Boolean,
        starting: Boolean,
        path: String? = null,
        exportedPath: String? = null,
    ): String =
        if (starting) {
            if (partialRecording) "Recording started (video only)" else "Recording started"
        } else {
            when {
                exportedPath != null -> "Recording exported to $exportedPath"
                path != null -> "Recording saved to $path"
                else -> "Recording stopped"
            }
        }
}
