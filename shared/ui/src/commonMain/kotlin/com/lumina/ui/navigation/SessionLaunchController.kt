package com.lumina.ui.navigation

import com.lumina.domain.model.ConnectionProfile
import com.lumina.ui.viewmodel.session.SessionCredentialKind
import kotlinx.coroutines.CancellationException

/**
 * Session-launch preflight, extracted from [LuminaNavHost] so the dedup /
 * credential-dialog / failure-snackbar flow is testable without a Compose or
 * navigation runtime. The NavHost keeps ownership of the back stack, dialogs
 * and snackbars through the injected lambdas; this controller owns only the
 * sequencing: policy gate → resolve → credential branch → open or offer.
 */
internal class SessionLaunchController(
    private val shouldOpenSession: (topRoute: Any?, hostId: String) -> Boolean,
    private val resolveProfile: suspend (hostId: String) -> ConnectionProfile,
    private val requiredCredential: suspend (profile: ConnectionProfile, hostId: String) -> SessionCredentialKind?,
    private val openSession: (hostId: String, companionMode: Boolean) -> Unit,
    private val onPreflightFailed: suspend (Exception) -> Unit,
) {
    /**
     * Resolves [hostId] and either pushes the session route or offers the
     * credential dialog through [SessionLaunchGate.offer]. Duplicate taps
     * while a resolve is in flight are dropped by [SessionLaunchGate.begin];
     * a resolve failure cancels the launch and surfaces the snackbar, always
     * releasing the gate in [SessionLaunchGate.finishResolving].
     */
    suspend fun requestSession(gate: SessionLaunchGate, topRoute: Any?, hostId: String, companionMode: Boolean = false) {
        if (!shouldOpenSession(topRoute, hostId) || !gate.begin()) return
        try {
            val profile = resolveProfile(hostId)
            val kind = requiredCredential(profile, hostId)
            if (kind == null) {
                openSession(hostId, companionMode)
            } else {
                gate.offer(PendingSessionLaunch(hostId, companionMode, profile, kind))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            onPreflightFailed(failure)
        } finally {
            gate.finishResolving()
        }
    }
}
