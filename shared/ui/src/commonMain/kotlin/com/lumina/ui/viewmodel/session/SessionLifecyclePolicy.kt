package com.lumina.ui.viewmodel.session

import com.lumina.connectivity.registry.RecoveryState
import com.lumina.connectivity.resolver.RouteResolutionException
import com.lumina.connectivity.resolver.RouteResolutionFailure
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.security.UntrustedHostException
import com.lumina.engine.runtime.RuntimeIdentityGateException
import com.lumina.engine.rust.RustBridgeErrorMapping
import com.lumina.ui.res.Res
import com.lumina.ui.res.msg_reconnecting_try_of_in_s
import com.lumina.ui.res.msg_recording_exported_to
import com.lumina.ui.res.msg_recording_saved_to
import com.lumina.ui.res.msg_recording_started
import com.lumina.ui.res.msg_recording_started_video_only
import com.lumina.ui.res.msg_recording_stopped
import com.lumina.ui.text.UiText
import com.lumina.ui.text.uiText
import com.lumina.ui.viewmodel.ConnectionErrorMessages

/**
 * Pure session lifecycle rules — reconnect policy, recording toast copy, and
 * connect-time validation helpers.
 *
 * Extracted so contracts are unit-testable without DI (mirrors [SessionInputMath]).
 * Coordinators / ViewModels delegate here; do not duplicate this logic elsewhere.
 */
object SessionLifecyclePolicy {
    /** Max automatic reconnect attempts after a transient disconnect. */
    const val MAX_AUTO_RECONNECT_ATTEMPTS: Int = 5

    /** Auto-reconnect only when the user opted in AND the failure looks transient. */
    fun shouldAutoReconnect(config: LuminaConfig, message: String): Boolean =
        config.app.autoReconnectSessions && RustBridgeErrorMapping.isReconnectableFailure(message)

    /** Preserve original failure semantics when humanized copy omits them. */
    fun reconnectReason(error: Throwable, message: String): String? {
        if (error is IllegalArgumentException || error is UntrustedHostException || error is RuntimeIdentityGateException) return null
        // Screen Sharing that is switched off stays off until someone turns it on: say how,
        // rather than retrying behind "Connection interrupted".
        if (message == ConnectionErrorMessages.MAC_SCREEN_SHARING_OFF || message == ConnectionErrorMessages.VNC_REFUSED) return null
        val reconnectable = if (error is RouteResolutionException) {
            if (error.state.recovery != RecoveryState.RETRY_ROUTE) return null
            val transientRoute = when (error.failure) {
                RouteResolutionFailure.DIRECT_ENDPOINT_UNAVAILABLE,
                RouteResolutionFailure.TAILSCALE_PEER_UNAVAILABLE,
                -> true
                RouteResolutionFailure.DIRECT_ROUTE_DISABLED -> false
            }
            transientRoute && (error.detail == null || RustBridgeErrorMapping.isReconnectableFailure(error.detail))
        } else {
            RustBridgeErrorMapping.isReconnectableFailure(error)
        }
        if (!reconnectable) return null
        // The existing scheduler still applies opt-in, budget and message policy.
        return message.takeIf { RustBridgeErrorMapping.isReconnectableFailure(it) } ?: ConnectionErrorMessages.INTERRUPTED
    }

    /**
     * Delay before attempt [attemptIndex] (0-based), or null when the budget is exhausted.
     * Sequence: 2s, 4s, 8s, 16s, 30s — then stop (user can still tap Retry).
     */
    fun nextReconnectDelayMs(attemptIndex: Int): Long? {
        if (attemptIndex < 0 || attemptIndex >= MAX_AUTO_RECONNECT_ATTEMPTS) return null
        val seconds =
            when (attemptIndex) {
                0 -> 2L
                1 -> 4L
                2 -> 8L
                3 -> 16L
                else -> 30L
            }
        return seconds * 1_000L
    }

    /**
     * Single decision point for the auto-reconnect orchestration in SessionViewModel.
     * Precedence: config/transient gate → attempt budget exhaustion → user-cancel
     * bail ([currentStatus] already left RECONNECTING) → wait for the next attempt.
     */
    fun autoReconnectDecision(
        attemptIndex: Int,
        config: LuminaConfig,
        message: String,
        currentStatus: ConnectionStatus,
    ): AutoReconnectDecision = when {
        !shouldAutoReconnect(config, message) -> AutoReconnectDecision.SKIP
        nextReconnectDelayMs(attemptIndex) == null -> AutoReconnectDecision.EXHAUSTED
        currentStatus != ConnectionStatus.RECONNECTING -> AutoReconnectDecision.SKIP
        else -> AutoReconnectDecision.WAIT
    }

    /** User-facing status while waiting to reconnect. */
    fun reconnectingStatusMessage(attemptIndex: Int, delayMs: Long): UiText {
        val attempt = attemptIndex + 1
        val secs = (delayMs / 1000L).coerceAtLeast(1L)
        return uiText(Res.string.msg_reconnecting_try_of_in_s, attempt, MAX_AUTO_RECONNECT_ATTEMPTS, secs)
    }

    /**
     * Recording toast copy. [exportedPath] (final render) takes precedence over
     * the raw [path]; a missing [starting] with neither yields "Recording stopped".
     */
    fun recordingToastMessage(partialRecording: Boolean, starting: Boolean, path: String? = null, exportedPath: String? = null): UiText =
        if (starting) {
            if (partialRecording) uiText(Res.string.msg_recording_started_video_only) else uiText(Res.string.msg_recording_started)
        } else {
            when {
                exportedPath != null -> uiText(Res.string.msg_recording_exported_to, exportedPath)
                path != null -> uiText(Res.string.msg_recording_saved_to, path)
                else -> uiText(Res.string.msg_recording_stopped)
            }
        }

    /**
     * Whether a relay device password is required before opening a relay session.
     * Blank / whitespace-only passwords are rejected.
     */
    fun requiresRelayPassword(password: String?): Boolean = password.isNullOrBlank()

    /**
     * Cert-trust gate: unpinned hosts need a TOFU prompt; pinned mismatches are hard errors.
     * Returns a stable reason token for UI branching (not user-facing copy).
     */
    fun certTrustDecision(hostId: String, observedFingerprint: String, pinnedFingerprints: Map<String, String>): CertTrustDecision {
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

/** Outcome of [SessionLifecyclePolicy.autoReconnectDecision]. */
enum class AutoReconnectDecision {
    /** Schedule the next attempt after [SessionLifecyclePolicy.nextReconnectDelayMs]. */
    WAIT,

    /** Attempt budget spent — surface the exhaustion message and stop. */
    EXHAUSTED,

    /** Auto-reconnect disabled, non-transient failure, or user already cancelled. */
    SKIP,
}
