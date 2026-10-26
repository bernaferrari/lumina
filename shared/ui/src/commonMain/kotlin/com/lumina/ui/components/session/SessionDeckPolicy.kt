package com.lumina.ui.components.session

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.lumina.engine.protocol.*
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.ui.res.*
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.StringResource

internal fun companionControlsUnavailableReason(
    snapshot: DesktopCompanionSnapshot?,
    watchOnly: Boolean,
    errorMessage: String?,
): StringResource? = when {
    watchOnly -> Res.string.sui_deck_view_only_actions_disabled
    errorMessage != null -> Res.string.sui_deck_could_not_update_controls
    snapshot == null -> Res.string.sui_connecting_to_your_computer
    !snapshot.supported -> Res.string.sui_deck_controls_not_supported
    else -> null
}

/** What a person can do in the session deck, split by how the control reaches the computer. */
internal data class SessionControlCapabilities(
    /** Raw keyboard/pointer input over the live connection. Never a video setting. */
    val literalInputEnabled: Boolean,
    /** Companion-API actions: window focus, workspaces, shortcuts. Needs snapshot.supported. */
    val semanticActionsEnabled: Boolean,
)

/**
 * The deck's split capability gate (RVW-A). The old single `enabled` conflated three
 * capabilities, so a Sunshine-only session (snapshot.supported = false) could show
 * video but never type or click.
 *
 * Literal input rides whichever connection is live: the Sunshine stream when it
 * is streaming, or the session's own authenticated connection otherwise
 * ([sessionConnectionAvailable] — a companion session keeps typing and clicking
 * with the video fully stopped). A paired Sunshine identity is not an input
 * route until its stream is live. A Sunshine-only session has no session
 * connection to fall back on, so its input requires its own stream. The
 * remote's gate still checks which route is live when a batch is delivered.
 *
 * Semantic actions need the desktop companion API (snapshot.supported) and keep
 * the former `enabled` semantics exactly.
 */
internal fun sessionControlCapabilities(
    snapshot: DesktopCompanionSnapshot?,
    watchOnly: Boolean,
    errorMessage: String?,
    sunshineControllerAvailable: Boolean,
    sunshineStreamLive: Boolean,
    /** The session's authenticated connection can carry literal input with the stream stopped. */
    sessionConnectionAvailable: Boolean = false,
): SessionControlCapabilities {
    val semanticActionsEnabled = snapshot?.supported == true && !watchOnly && errorMessage == null
    val sunshineInputPathReady = sunshineControllerAvailable && sunshineStreamLive
    // Companion metadata failures disable semantic controls, not a separate,
    // authenticated keyboard/pointer route that is still live.
    val literalInputEnabled = !watchOnly && (sunshineInputPathReady || sessionConnectionAvailable)
    return SessionControlCapabilities(
        literalInputEnabled = literalInputEnabled,
        semanticActionsEnabled = semanticActionsEnabled,
    )
}

/**
 * Header sub-state (RVW-BB): the header says exactly what connection state the
 * session has, never more. A Sunshine-only session IS its stream — before it
 * starts there is nothing connected, and the copy says so. A companion session's
 * desktop controls ride the session connection, so they stay connected when the
 * video is off or fails.
 */
internal fun sunshineDeckSubstate(
    videoOnly: Boolean,
    companionControls: Boolean,
    videoEnabled: Boolean,
    identityAvailable: Boolean,
    phase: SunshineStreamPhase,
    error: String?,
    videoStalled: Boolean = false,
): StringResource? = when {
    // A live stall needs feedback even though the transport is still connected.
    phase == SunshineStreamPhase.STREAMING && videoStalled ->
        Res.string.sui_substate_video_interrupted
    phase == SunshineStreamPhase.STREAMING -> null
    companionControls && !videoEnabled -> Res.string.sui_substate_video_off
    companionControls && (error != null || phase == SunshineStreamPhase.FAILED) ->
        Res.string.sui_substate_video_unavailable
    !videoOnly -> null
    !videoEnabled -> Res.string.sui_substate_stream_stopped
    error != null || phase == SunshineStreamPhase.FAILED -> Res.string.sui_substate_connection_interrupted
    !identityAvailable -> Res.string.sui_substate_pairing_required
    else -> Res.string.sui_substate_ready_to_connect
}

@Composable
internal fun CompanionSection(title: String, trailing: @Composable () -> Unit = {}) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
        trailing()
    }
}

/**
 * The session's single appearance decision (RVW-U + N10): the host's theme
 * colors when match-host is on and the snapshot carries a readable theme, else
 * the viewer's own [localScheme] untouched — never a hardcoded palette. The
 * deck, the companion system bars and the FineControlStyle consumers all
 * receive this resolved scheme; none re-decides.
 */
internal fun resolveSessionAppearance(
    hostTheme: DesktopCompanionTheme?,
    matchHostTheme: Boolean,
    localScheme: androidx.compose.material3.ColorScheme,
): androidx.compose.material3.ColorScheme = hostTheme
    ?.takeIf { matchHostTheme }
    ?.let { com.lumina.ui.theme.hostOmarchyTheme(it.name, it.background, it.foreground, it.accent)?.colorScheme() }
    ?: localScheme

/**
 * The single host-theme decision (RVW-U): the session resolves the snapshot's theme
 * against the match-host preference once, and every surface — deck, system bars,
 * host-themed chrome — consumes the result. No surface re-decides.
 */
internal fun resolveHostTheme(snapshotTheme: DesktopCompanionTheme?, matchHostTheme: Boolean): DesktopCompanionTheme? =
    snapshotTheme?.takeIf { matchHostTheme }

/** Narrow headers collapse the workspace strip into one chip (RVW-R); wide ones keep the strip. */
internal fun compactSessionHeader(width: androidx.compose.ui.unit.Dp): Boolean = width < 600.dp

/** Returns the destination workspace after a committed horizontal swipe. */
internal fun companionWorkspaceTargetIndex(activeIndex: Int?, dragDistance: Float, workspaceCount: Int, thresholdPx: Float = 48f): Int? {
    if (activeIndex == null || workspaceCount == 0 || kotlin.math.abs(dragDistance) < thresholdPx) return null
    val active = activeIndex.coerceIn(0, workspaceCount - 1)
    return (active + if (dragDistance < 0f) 1 else -1).coerceIn(0, workspaceCount - 1)
}

/**
 * Keeps the companion snapshot fresh while the deck is shown. The loop outlives
 * recomposition, so it always calls the latest callbacks and reads the latest video
 * switch rather than the ones it started with.
 */
@Composable
internal fun CompanionSnapshotPolling(
    videoOnly: Boolean,
    fullScreen: Boolean,
    sunshineIdentityAvailable: Boolean,
    nativeVideo: Boolean,
    sunshineVideoEnabled: Boolean,
    onRefresh: () -> Unit,
    onProbeSunshine: () -> Unit,
    intervalMillis: Long = 2_000,
) {
    val refresh by rememberUpdatedState(onRefresh)
    val probeSunshine by rememberUpdatedState(onProbeSunshine)
    val videoEnabled by rememberUpdatedState(sunshineVideoEnabled)
    LaunchedEffect(videoOnly, fullScreen, sunshineIdentityAvailable, nativeVideo, intervalMillis) {
        // A Sunshine-only session has no companion engine to poll. Probe once
        // when unpaired so its pairing controls know whether the host is up.
        // A paired session starts its stream from the connection owner, where
        // that attempt also supplies the bounded offline error.
        if (videoOnly) {
            if (videoEnabled && !sunshineIdentityAvailable) probeSunshine()
        } else {
            refresh()
            if (fullScreen && !nativeVideo) probeSunshine()
            while (true) {
                delay(intervalMillis)
                refresh()
            }
        }
    }
}
