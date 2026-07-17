package com.luminaflex.ui.viewmodel.session

import com.luminaflex.domain.model.LuminaConfig
import com.luminaflex.engine.rust.RustBridgeErrorMapping

/**
 * Pure session lifecycle rules — reconnect policy, recording toast copy, and
 * connect-time validation helpers.
 *
 * Extracted so contracts are unit-testable without DI (mirrors [SessionInputMath]).
 * Coordinators / ViewModels delegate here; do not duplicate this logic elsewhere.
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

    /**
     * Whether a relay device password is required before opening a relay session.
     * Blank / whitespace-only passwords are rejected.
     */
    fun requiresRelayPassword(password: String?): Boolean =
        password.isNullOrBlank()

    /**
     * Cert-trust gate: unpinned hosts need a TOFU prompt; pinned mismatches are hard errors.
     * Returns a stable reason token for UI branching (not user-facing copy).
     */
    fun certTrustDecision(
        hostId: String,
        observedFingerprint: String,
        pinnedFingerprints: Map<String, String>,
    ): CertTrustDecision {
        val pinned = pinnedFingerprints[hostId]?.trim()?.lowercase().orEmpty()
        val observed = observedFingerprint.trim().lowercase()
        return when {
            pinned.isEmpty() -> CertTrustDecision.NEEDS_PROMPT
            pinned == observed -> CertTrustDecision.TRUSTED
            else -> CertTrustDecision.MISMATCH
        }
    }
}

enum class CertTrustDecision {
    TRUSTED,
    NEEDS_PROMPT,
    MISMATCH,
}
