package com.lumina.ui.components.session

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lumina.engine.protocol.DesktopCompanionSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Why a pending window selection ended without the host confirming focus. */
internal enum class SessionSelectionFailure { WindowGone, Unavailable, Unconfirmed }

/**
 * The deck's single pending-selection owner (N11). Window focusing used to be
 * tracked twice — the deck and each picker each ran their own snapshot watcher
 * and their own 5-second timeout — so one tap could arm two racing timers. One
 * coordinator now owns the whole lifecycle: pickers call [request] and [cancel]
 * and render [requested]/[failure]; whoever sees the freshest snapshot reports
 * it through [observe], which alone decides whether the request was accepted,
 * lost, or disabled. Exactly one timeout job exists at a time; a new request
 * replaces it.
 *
 * The state is keyed by the coordinator's owner (stable computer/session id),
 * never by the display name, so renaming a computer cannot drop a pending
 * selection or the picker's search mid-flight.
 */
internal class SessionSelectionCoordinator(private val scope: CoroutineScope, private val timeoutMillis: Long = SELECTION_TIMEOUT_MILLIS) {
    /** The address whose focus was requested and not confirmed by the host yet. */
    var requested by mutableStateOf<String?>(null)
        private set

    /** The last address the host was observed focusing after a request. */
    var accepted by mutableStateOf<String?>(null)
        private set

    /** The last terminal outcome of a request that the host never confirmed. */
    var failure by mutableStateOf<SessionSelectionFailure?>(null)
        private set

    private var timeout: Job? = null

    /** Asks the host to focus [address]; replaces any pending request and its timer. */
    fun request(address: String) {
        timeout?.cancel()
        requested = address
        accepted = null
        failure = null
        timeout = scope.launch {
            delay(timeoutMillis)
            timeout = null
            requested = null
            failure = SessionSelectionFailure.Unconfirmed
        }
    }

    /** Ends the pending selection as confirmed: the host focused the address. */
    fun accept(address: String) {
        timeout?.cancel()
        timeout = null
        requested = null
        failure = null
        accepted = address
    }

    /** Ends the pending selection with a reason; the host never confirmed focus. */
    fun fail(reason: SessionSelectionFailure) {
        timeout?.cancel()
        timeout = null
        requested = null
        failure = reason
    }

    /** Drops the pending request without a verdict (picker closed, session changed). */
    fun cancel() {
        timeout?.cancel()
        timeout = null
        requested = null
        accepted = null
    }

    /** Consumes one acceptance so reopening cannot replay it. */
    fun consumeAcceptance(): String? = accepted.also { accepted = null }

    /**
     * Observes the latest snapshot against the pending request. Returns the
     * failure that was applied, or null when nothing was pending or the request
     * was accepted. A null [snapshot] or a missing window means the target is
     * gone; [enabled] is the semantic-action gate (unsupported, view-only, or
     * errored sessions cannot focus anything).
     */
    fun observe(snapshot: DesktopCompanionSnapshot?, enabled: Boolean): SessionSelectionFailure? {
        val address = requested ?: return null
        val windows = snapshot?.windows
        return when {
            windows == null || windows.none { it.address == address } -> {
                fail(SessionSelectionFailure.WindowGone)
                SessionSelectionFailure.WindowGone
            }
            !enabled -> {
                fail(SessionSelectionFailure.Unavailable)
                SessionSelectionFailure.Unavailable
            }
            windows.any { it.address == address && it.focused } -> {
                accept(address)
                null
            }
            else -> null
        }
    }

    companion object {
        /** How long a focus request may stay unconfirmed before it is called out. */
        const val SELECTION_TIMEOUT_MILLIS = 5_000L
    }
}

/** A picker's default coordinator, owned by its composition. */
@androidx.compose.runtime.Composable
internal fun rememberSessionSelection(): SessionSelectionCoordinator {
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    return androidx.compose.runtime.remember(scope) { SessionSelectionCoordinator(scope) }
}
