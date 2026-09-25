package com.lumina.engine.lifecycle

import com.lumina.engine.quality.QualityLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The independently observable phases of the semantic control connection.
 *
 * [CONNECTED] means that companion actions can be sent. It deliberately says
 * nothing about the video connection.
 */
enum class CompanionLifecyclePhase {
    STOPPED,
    CONNECTING,
    CONNECTED,
    RECOVERING,
    DENIED,
    FAILED,
}

/** The independently observable phases of the optional video connection. */
enum class VideoLifecyclePhase {
    STOPPED,
    WAITING_FOR_SURFACE,
    CONNECTING,
    STREAMING,
    RECOVERING,
    DENIED,
    FAILED,
}

enum class CompanionVideoAppVisibility {
    FOREGROUND,
    BACKGROUND,
}

enum class CompanionVideoFailureCode {
    AUTHORIZATION,
    UNSUPPORTED,
    TRANSPORT,
    CODEC,
    SURFACE,
    INPUT,
    UNKNOWN,
}

/** A safe, typed failure summary. Do not put credentials or endpoints here. */
data class CompanionVideoFailure(val code: CompanionVideoFailureCode, val recoverable: Boolean)

/**
 * A lease identifies both the connection attempt and the authorization epoch
 * that permitted it. Native callbacks and input must carry this lease back to
 * the coordinator before they are admitted.
 */
data class CompanionVideoLease(val connectionId: Long, val authorizationEpoch: Long)

data class CompanionLifecycleStatus(
    val phase: CompanionLifecyclePhase = CompanionLifecyclePhase.STOPPED,
    val lease: CompanionVideoLease? = null,
    val failure: CompanionVideoFailure? = null,
    val recoveryAttempt: Int = 0,
)

data class VideoLifecycleStatus(
    val phase: VideoLifecyclePhase = VideoLifecyclePhase.STOPPED,
    val lease: CompanionVideoLease? = null,
    val failure: CompanionVideoFailure? = null,
    val recoveryAttempt: Int = 0,
)

/**
 * State for one logical session. Companion and video are intentionally
 * separate state machines: either one can be useful while the other is down.
 */
data class CompanionVideoLifecycleState(
    val companion: CompanionLifecycleStatus = CompanionLifecycleStatus(),
    val video: VideoLifecycleStatus = VideoLifecycleStatus(),
    val visibility: CompanionVideoAppVisibility = CompanionVideoAppVisibility.FOREGROUND,
    val authorized: Boolean = true,
    val authorizationEpoch: Long = 0L,
    val companionRequested: Boolean = false,
    val videoRequested: Boolean = false,
    val surfaceAttached: Boolean = false,
    val closed: Boolean = false,
) {
    val controlsAvailable: Boolean
        get() = authorized && companion.phase == CompanionLifecyclePhase.CONNECTED

    val videoAvailable: Boolean
        get() = authorized && video.phase == VideoLifecyclePhase.STREAMING

    val fullyOperational: Boolean
        get() = controlsAvailable && videoAvailable
}

/** Events are reducer inputs; platform work is represented by effects below. */
sealed interface CompanionVideoLifecycleEvent {
    data object StartCompanion : CompanionVideoLifecycleEvent
    data object StopCompanion : CompanionVideoLifecycleEvent
    data class CompanionConnected(val lease: CompanionVideoLease) : CompanionVideoLifecycleEvent
    data class CompanionFailed(val lease: CompanionVideoLease, val failure: CompanionVideoFailure) : CompanionVideoLifecycleEvent
    data class CompanionDenied(
        val lease: CompanionVideoLease,
        val failure: CompanionVideoFailure = CompanionVideoFailure(
            CompanionVideoFailureCode.AUTHORIZATION,
            recoverable = false,
        ),
    ) : CompanionVideoLifecycleEvent

    data object StartVideo : CompanionVideoLifecycleEvent
    data object StopVideo : CompanionVideoLifecycleEvent
    data object SurfaceAttached : CompanionVideoLifecycleEvent
    data object SurfaceDetached : CompanionVideoLifecycleEvent
    data class VideoConnected(val lease: CompanionVideoLease) : CompanionVideoLifecycleEvent
    data class VideoFailed(val lease: CompanionVideoLease, val failure: CompanionVideoFailure) : CompanionVideoLifecycleEvent
    data class VideoDenied(
        val lease: CompanionVideoLease,
        val failure: CompanionVideoFailure = CompanionVideoFailure(
            CompanionVideoFailureCode.AUTHORIZATION,
            recoverable = false,
        ),
    ) : CompanionVideoLifecycleEvent

    data object AppBackgrounded : CompanionVideoLifecycleEvent
    data object AppForegrounded : CompanionVideoLifecycleEvent

    /** Changing the epoch invalidates all leases from the previous identity. */
    data class AuthorizationChanged(val epoch: Long, val granted: Boolean) : CompanionVideoLifecycleEvent

    data object Close : CompanionVideoLifecycleEvent
}

/** Effects are ordered. Execute them serially, off the UI thread. */
sealed interface CompanionVideoLifecycleEffect {
    data class ConnectCompanion(val lease: CompanionVideoLease, val attempt: Int) : CompanionVideoLifecycleEffect

    data class DisconnectCompanion(val lease: CompanionVideoLease) : CompanionVideoLifecycleEffect

    data class ConnectVideo(val lease: CompanionVideoLease, val attempt: Int) : CompanionVideoLifecycleEffect

    data class DisconnectVideo(val lease: CompanionVideoLease) : CompanionVideoLifecycleEffect
}

data class CompanionVideoLifecycleTransition(
    val state: CompanionVideoLifecycleState,
    val effects: List<CompanionVideoLifecycleEffect> = emptyList(),
)

/**
 * Deterministic companion/video reducer.
 *
 * The coordinator owns intent and admission state, not sockets or decoders.
 * A platform adapter executes [CompanionVideoLifecycleTransition.effects] in
 * order on its worker scope, then feeds completion/failure events back here.
 * This keeps cleanup-before-replacement explicit without making the UI thread
 * responsible for native teardown.
 */
class CompanionVideoLifecycleCoordinator(initialState: CompanionVideoLifecycleState = CompanionVideoLifecycleState()) {
    private val mutableState = MutableStateFlow(initialState)
    private val dispatchLock = QualityLock()
    private var nextConnectionId = initialState.maxLeaseId() + 1L

    val state: StateFlow<CompanionVideoLifecycleState> = mutableState.asStateFlow()

    /** Dispatches one event and returns the resulting state plus ordered effects. */
    fun dispatch(event: CompanionVideoLifecycleEvent): CompanionVideoLifecycleTransition = dispatchLock.withLock {
        val current = state.value
        if (current.closed && event !is CompanionVideoLifecycleEvent.Close) {
            CompanionVideoLifecycleTransition(current)
        } else {
            val effects = mutableListOf<CompanionVideoLifecycleEffect>()
            val next = when (event) {
                CompanionVideoLifecycleEvent.StartCompanion -> startCompanion(current, effects)
                CompanionVideoLifecycleEvent.StopCompanion -> stopCompanion(current, effects)
                is CompanionVideoLifecycleEvent.CompanionConnected -> companionConnected(current, event.lease, effects)
                is CompanionVideoLifecycleEvent.CompanionFailed -> companionFailed(current, event.lease, event.failure, effects)
                is CompanionVideoLifecycleEvent.CompanionDenied -> companionDenied(current, event.lease, event.failure, effects)

                CompanionVideoLifecycleEvent.StartVideo -> startVideo(current, effects)
                CompanionVideoLifecycleEvent.StopVideo -> stopVideo(current, effects)
                CompanionVideoLifecycleEvent.SurfaceAttached -> surfaceAttached(current, effects)
                CompanionVideoLifecycleEvent.SurfaceDetached -> surfaceDetached(current, effects)
                is CompanionVideoLifecycleEvent.VideoConnected -> videoConnected(current, event.lease, effects)
                is CompanionVideoLifecycleEvent.VideoFailed -> videoFailed(current, event.lease, event.failure, effects)
                is CompanionVideoLifecycleEvent.VideoDenied -> videoDenied(current, event.lease, event.failure, effects)

                CompanionVideoLifecycleEvent.AppBackgrounded -> background(current, effects)
                CompanionVideoLifecycleEvent.AppForegrounded -> foreground(current, effects)
                is CompanionVideoLifecycleEvent.AuthorizationChanged -> authorizationChanged(current, event, effects)
                CompanionVideoLifecycleEvent.Close -> close(current, effects)
            }
            mutableState.value = next
            CompanionVideoLifecycleTransition(next, effects.toList())
        }
    }

    /** True only for the currently connected, authorized companion lease. */
    fun acceptsCompanionInput(lease: CompanionVideoLease): Boolean {
        val current = state.value
        return !current.closed && current.controlsAvailable && current.companion.lease == lease
    }

    /** True only for the currently admitted video lease. */
    fun acceptsVideoCallback(lease: CompanionVideoLease): Boolean {
        val current = state.value
        return !current.closed &&
            current.authorized &&
            current.video.lease == lease &&
            current.video.phase in setOf(
                VideoLifecyclePhase.CONNECTING,
                VideoLifecyclePhase.RECOVERING,
                VideoLifecyclePhase.STREAMING,
            )
    }

    private fun startCompanion(
        current: CompanionVideoLifecycleState,
        effects: MutableList<CompanionVideoLifecycleEffect>,
    ): CompanionVideoLifecycleState {
        if (!current.authorized) {
            return current.copy(
                companionRequested = false,
                companion = CompanionLifecycleStatus(
                    phase = CompanionLifecyclePhase.DENIED,
                    failure = authorizationFailure(),
                ),
            )
        }
        if (current.companion.phase in setOf(CompanionLifecyclePhase.CONNECTING, CompanionLifecyclePhase.CONNECTED)) {
            return current.copy(companionRequested = true)
        }
        val lease = newLease(current)
        effects += CompanionVideoLifecycleEffect.ConnectCompanion(lease, attempt = 0)
        return current.copy(
            companionRequested = true,
            companion = CompanionLifecycleStatus(
                phase = CompanionLifecyclePhase.CONNECTING,
                lease = lease,
            ),
        )
    }

    private fun stopCompanion(
        current: CompanionVideoLifecycleState,
        effects: MutableList<CompanionVideoLifecycleEffect>,
    ): CompanionVideoLifecycleState {
        current.companion.lease?.let { effects += CompanionVideoLifecycleEffect.DisconnectCompanion(it) }
        return current.copy(
            companionRequested = false,
            companion = CompanionLifecycleStatus(),
        )
    }

    private fun companionConnected(
        current: CompanionVideoLifecycleState,
        lease: CompanionVideoLease,
        effects: MutableList<CompanionVideoLifecycleEffect>,
    ): CompanionVideoLifecycleState {
        // A callback from a retired attempt is discarded, never sent back to
        // the transport as a cleanup command for a lease we no longer own.
        if (!current.companion.owns(lease)) return current
        if (!current.companionRequested || !current.authorized) {
            effects += CompanionVideoLifecycleEffect.DisconnectCompanion(lease)
            return current
        }
        return current.copy(
            companion = current.companion.copy(
                phase = CompanionLifecyclePhase.CONNECTED,
                failure = null,
            ),
        )
    }

    private fun companionFailed(
        current: CompanionVideoLifecycleState,
        lease: CompanionVideoLease,
        failure: CompanionVideoFailure,
        effects: MutableList<CompanionVideoLifecycleEffect>,
    ): CompanionVideoLifecycleState {
        if (!current.companion.owns(lease)) return current
        effects += CompanionVideoLifecycleEffect.DisconnectCompanion(lease)
        if (!current.companionRequested || !current.authorized || !failure.recoverable) {
            return current.copy(
                companion = CompanionLifecycleStatus(
                    phase = if (current.authorized) CompanionLifecyclePhase.FAILED else CompanionLifecyclePhase.DENIED,
                    failure = failure,
                ),
            )
        }
        val replacement = newLease(current)
        val attempt = current.companion.recoveryAttempt + 1
        effects += CompanionVideoLifecycleEffect.ConnectCompanion(replacement, attempt)
        return current.copy(
            companion = CompanionLifecycleStatus(
                phase = CompanionLifecyclePhase.RECOVERING,
                lease = replacement,
                failure = failure,
                recoveryAttempt = attempt,
            ),
        )
    }

    private fun companionDenied(
        current: CompanionVideoLifecycleState,
        lease: CompanionVideoLease,
        failure: CompanionVideoFailure,
        effects: MutableList<CompanionVideoLifecycleEffect>,
    ): CompanionVideoLifecycleState {
        if (!current.companion.owns(lease)) return current
        effects += CompanionVideoLifecycleEffect.DisconnectCompanion(lease)
        return current.copy(
            companion = CompanionLifecycleStatus(
                phase = CompanionLifecyclePhase.DENIED,
                failure = failure.copy(recoverable = false),
            ),
        )
    }

    private fun startVideo(
        current: CompanionVideoLifecycleState,
        effects: MutableList<CompanionVideoLifecycleEffect>,
    ): CompanionVideoLifecycleState {
        if (!current.authorized) {
            return current.copy(
                videoRequested = false,
                video = VideoLifecycleStatus(
                    phase = VideoLifecyclePhase.DENIED,
                    failure = authorizationFailure(),
                ),
            )
        }
        if (current.video.phase in setOf(VideoLifecyclePhase.CONNECTING, VideoLifecyclePhase.STREAMING, VideoLifecyclePhase.RECOVERING)) {
            return current.copy(videoRequested = true)
        }
        if (!current.surfaceAttached || current.visibility == CompanionVideoAppVisibility.BACKGROUND) {
            return current.copy(
                videoRequested = true,
                video = VideoLifecycleStatus(phase = VideoLifecyclePhase.WAITING_FOR_SURFACE),
            )
        }
        return beginVideoConnection(current.copy(videoRequested = true), effects)
    }

    private fun stopVideo(
        current: CompanionVideoLifecycleState,
        effects: MutableList<CompanionVideoLifecycleEffect>,
    ): CompanionVideoLifecycleState {
        current.video.lease?.let { effects += CompanionVideoLifecycleEffect.DisconnectVideo(it) }
        return current.copy(
            videoRequested = false,
            video = VideoLifecycleStatus(),
        )
    }

    private fun surfaceAttached(
        current: CompanionVideoLifecycleState,
        effects: MutableList<CompanionVideoLifecycleEffect>,
    ): CompanionVideoLifecycleState {
        val next = current.copy(surfaceAttached = true)
        return if (next.videoRequested &&
            next.video.phase == VideoLifecyclePhase.WAITING_FOR_SURFACE &&
            next.visibility == CompanionVideoAppVisibility.FOREGROUND
        ) {
            beginVideoConnection(next, effects)
        } else {
            next
        }
    }

    private fun surfaceDetached(
        current: CompanionVideoLifecycleState,
        effects: MutableList<CompanionVideoLifecycleEffect>,
    ): CompanionVideoLifecycleState {
        val next = current.copy(surfaceAttached = false)
        return if (next.video.phase in
            setOf(VideoLifecyclePhase.CONNECTING, VideoLifecyclePhase.STREAMING, VideoLifecyclePhase.RECOVERING)
        ) {
            next.video.lease?.let { effects += CompanionVideoLifecycleEffect.DisconnectVideo(it) }
            next.copy(
                video = if (next.videoRequested) {
                    VideoLifecycleStatus(phase = VideoLifecyclePhase.WAITING_FOR_SURFACE)
                } else {
                    VideoLifecycleStatus()
                },
            )
        } else {
            next
        }
    }

    private fun beginVideoConnection(
        current: CompanionVideoLifecycleState,
        effects: MutableList<CompanionVideoLifecycleEffect>,
    ): CompanionVideoLifecycleState {
        val lease = newLease(current)
        effects += CompanionVideoLifecycleEffect.ConnectVideo(lease, attempt = current.video.recoveryAttempt)
        return current.copy(
            video = VideoLifecycleStatus(
                phase = VideoLifecyclePhase.CONNECTING,
                lease = lease,
                recoveryAttempt = current.video.recoveryAttempt,
            ),
        )
    }

    private fun videoConnected(
        current: CompanionVideoLifecycleState,
        lease: CompanionVideoLease,
        effects: MutableList<CompanionVideoLifecycleEffect>,
    ): CompanionVideoLifecycleState {
        if (!current.video.owns(lease)) return current
        if (!current.videoRequested || !current.surfaceAttached || current.visibility == CompanionVideoAppVisibility.BACKGROUND) {
            effects += CompanionVideoLifecycleEffect.DisconnectVideo(lease)
            return current.copy(
                video = if (current.videoRequested) {
                    VideoLifecycleStatus(phase = VideoLifecyclePhase.WAITING_FOR_SURFACE)
                } else {
                    VideoLifecycleStatus()
                },
            )
        }
        return current.copy(
            video = current.video.copy(
                phase = VideoLifecyclePhase.STREAMING,
                failure = null,
                recoveryAttempt = 0,
            ),
        )
    }

    private fun videoFailed(
        current: CompanionVideoLifecycleState,
        lease: CompanionVideoLease,
        failure: CompanionVideoFailure,
        effects: MutableList<CompanionVideoLifecycleEffect>,
    ): CompanionVideoLifecycleState {
        if (!current.video.owns(lease)) return current
        effects += CompanionVideoLifecycleEffect.DisconnectVideo(lease)
        if (!current.videoRequested || !current.authorized) {
            return current.copy(
                video = if (current.videoRequested) {
                    VideoLifecycleStatus(phase = VideoLifecyclePhase.DENIED, failure = authorizationFailure())
                } else {
                    VideoLifecycleStatus()
                },
            )
        }
        if (!failure.recoverable) {
            return current.copy(
                video = VideoLifecycleStatus(
                    phase = VideoLifecyclePhase.FAILED,
                    failure = failure,
                ),
            )
        }
        if (!current.surfaceAttached || current.visibility == CompanionVideoAppVisibility.BACKGROUND) {
            return current.copy(
                video = VideoLifecycleStatus(phase = VideoLifecyclePhase.WAITING_FOR_SURFACE),
            )
        }
        val replacement = newLease(current)
        val attempt = current.video.recoveryAttempt + 1
        effects += CompanionVideoLifecycleEffect.ConnectVideo(replacement, attempt)
        return current.copy(
            video = VideoLifecycleStatus(
                phase = VideoLifecyclePhase.RECOVERING,
                lease = replacement,
                failure = failure,
                recoveryAttempt = attempt,
            ),
        )
    }

    private fun videoDenied(
        current: CompanionVideoLifecycleState,
        lease: CompanionVideoLease,
        failure: CompanionVideoFailure,
        effects: MutableList<CompanionVideoLifecycleEffect>,
    ): CompanionVideoLifecycleState {
        if (!current.video.owns(lease)) return current
        effects += CompanionVideoLifecycleEffect.DisconnectVideo(lease)
        return current.copy(
            video = VideoLifecycleStatus(
                phase = VideoLifecyclePhase.DENIED,
                failure = failure.copy(recoverable = false),
            ),
        )
    }

    private fun background(
        current: CompanionVideoLifecycleState,
        effects: MutableList<CompanionVideoLifecycleEffect>,
    ): CompanionVideoLifecycleState {
        if (current.visibility == CompanionVideoAppVisibility.BACKGROUND) return current
        if (current.video.phase !in setOf(VideoLifecyclePhase.CONNECTING, VideoLifecyclePhase.STREAMING, VideoLifecyclePhase.RECOVERING)) {
            return current.copy(visibility = CompanionVideoAppVisibility.BACKGROUND)
        }
        current.video.lease?.let { effects += CompanionVideoLifecycleEffect.DisconnectVideo(it) }
        return current.copy(
            visibility = CompanionVideoAppVisibility.BACKGROUND,
            video = if (current.videoRequested) {
                VideoLifecycleStatus(phase = VideoLifecyclePhase.WAITING_FOR_SURFACE)
            } else {
                VideoLifecycleStatus()
            },
        )
    }

    private fun foreground(
        current: CompanionVideoLifecycleState,
        effects: MutableList<CompanionVideoLifecycleEffect>,
    ): CompanionVideoLifecycleState {
        val next = current.copy(visibility = CompanionVideoAppVisibility.FOREGROUND)
        return if (next.videoRequested && next.surfaceAttached && next.video.phase == VideoLifecyclePhase.WAITING_FOR_SURFACE) {
            beginVideoConnection(next, effects)
        } else {
            next
        }
    }

    private fun authorizationChanged(
        current: CompanionVideoLifecycleState,
        event: CompanionVideoLifecycleEvent.AuthorizationChanged,
        effects: MutableList<CompanionVideoLifecycleEffect>,
    ): CompanionVideoLifecycleState {
        if (event.epoch < current.authorizationEpoch ||
            (event.epoch == current.authorizationEpoch && event.granted == current.authorized)
        ) {
            return current
        }
        current.companion.lease?.let { effects += CompanionVideoLifecycleEffect.DisconnectCompanion(it) }
        current.video.lease?.let { effects += CompanionVideoLifecycleEffect.DisconnectVideo(it) }
        return current.copy(
            companion = CompanionLifecycleStatus(
                phase = if (event.granted) CompanionLifecyclePhase.STOPPED else CompanionLifecyclePhase.DENIED,
                failure = if (event.granted) null else authorizationFailure(),
            ),
            video = VideoLifecycleStatus(
                phase = if (event.granted) VideoLifecyclePhase.STOPPED else VideoLifecyclePhase.DENIED,
                failure = if (event.granted) null else authorizationFailure(),
            ),
            authorized = event.granted,
            authorizationEpoch = event.epoch,
            companionRequested = false,
            videoRequested = false,
        )
    }

    private fun close(
        current: CompanionVideoLifecycleState,
        effects: MutableList<CompanionVideoLifecycleEffect>,
    ): CompanionVideoLifecycleState {
        current.companion.lease?.let { effects += CompanionVideoLifecycleEffect.DisconnectCompanion(it) }
        current.video.lease?.let { effects += CompanionVideoLifecycleEffect.DisconnectVideo(it) }
        return current.copy(
            companion = CompanionLifecycleStatus(),
            video = VideoLifecycleStatus(),
            companionRequested = false,
            videoRequested = false,
            surfaceAttached = false,
            closed = true,
        )
    }

    private fun newLease(current: CompanionVideoLifecycleState): CompanionVideoLease =
        CompanionVideoLease(nextConnectionId++, current.authorizationEpoch)

    private fun authorizationFailure() = CompanionVideoFailure(CompanionVideoFailureCode.AUTHORIZATION, recoverable = false)
}

private fun CompanionLifecycleStatus.owns(lease: CompanionVideoLease): Boolean = this.lease == lease

private fun VideoLifecycleStatus.owns(lease: CompanionVideoLease): Boolean = this.lease == lease

private fun CompanionVideoLifecycleState.maxLeaseId(): Long = maxOf(companion.lease?.connectionId ?: 0L, video.lease?.connectionId ?: 0L)
