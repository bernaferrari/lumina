package com.luminaflex.engine.lifecycle

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CompanionVideoLifecycleCoordinatorTest {
    @Test
    fun controlOnlySessionDoesNotClaimVideo() {
        val coordinator = CompanionVideoLifecycleCoordinator()
        val connecting = coordinator.dispatch(CompanionVideoLifecycleEvent.StartCompanion)
        val controlLease = connecting.connectCompanion().lease

        assertEquals(CompanionLifecyclePhase.CONNECTING, connecting.state.companion.phase)
        assertEquals(VideoLifecyclePhase.STOPPED, connecting.state.video.phase)

        coordinator.dispatch(CompanionVideoLifecycleEvent.CompanionConnected(controlLease))
        val connected = coordinator.state.value
        assertEquals(CompanionLifecyclePhase.CONNECTED, connected.companion.phase)
        assertEquals(VideoLifecyclePhase.STOPPED, connected.video.phase)
        assertTrue(connected.controlsAvailable)
        assertFalse(connected.videoAvailable)
        assertFalse(connected.fullyOperational)
        assertTrue(coordinator.acceptsCompanionInput(controlLease))
    }

    @Test
    fun videoFailureRecoversWithoutErasingCompanionControls() {
        val coordinator = connectedWithVideo()
        val oldVideoLease = coordinator.state.value.video.lease!!
        val transition = coordinator.dispatch(
            CompanionVideoLifecycleEvent.VideoFailed(
                oldVideoLease,
                CompanionVideoFailure(CompanionVideoFailureCode.CODEC, recoverable = true),
            ),
        )

        assertEquals(CompanionLifecyclePhase.CONNECTED, transition.state.companion.phase)
        assertEquals(VideoLifecyclePhase.RECOVERING, transition.state.video.phase)
        assertTrue(transition.state.controlsAvailable)
        assertFalse(transition.state.videoAvailable)
        assertEquals(
            listOf(
                CompanionVideoLifecycleEffect.DisconnectVideo(oldVideoLease),
                transition.connectVideo(),
            ),
            transition.effects,
        )

        val replacement = transition.connectVideo().lease
        val stale = coordinator.dispatch(CompanionVideoLifecycleEvent.VideoConnected(oldVideoLease))
        assertEquals(VideoLifecyclePhase.RECOVERING, stale.state.video.phase)
        assertEquals(emptyList(), stale.effects)

        coordinator.dispatch(CompanionVideoLifecycleEvent.VideoConnected(replacement))
        assertEquals(VideoLifecyclePhase.STREAMING, coordinator.state.value.video.phase)
        assertTrue(coordinator.state.value.controlsAvailable)
    }

    @Test
    fun companionFailureDoesNotEraseStreamingVideo() {
        val coordinator = connectedWithVideo()
        val oldCompanionLease = coordinator.state.value.companion.lease!!
        val transition = coordinator.dispatch(
            CompanionVideoLifecycleEvent.CompanionFailed(
                oldCompanionLease,
                CompanionVideoFailure(CompanionVideoFailureCode.TRANSPORT, recoverable = true),
            ),
        )

        assertEquals(CompanionLifecyclePhase.RECOVERING, transition.state.companion.phase)
        assertEquals(VideoLifecyclePhase.STREAMING, transition.state.video.phase)
        assertFalse(transition.state.controlsAvailable)
        assertTrue(transition.state.videoAvailable)
    }

    @Test
    fun simultaneousFailuresRecoverIndependently() {
        val coordinator = connectedWithVideo()
        val oldCompanionLease = coordinator.state.value.companion.lease!!
        val oldVideoLease = coordinator.state.value.video.lease!!
        val failure = CompanionVideoFailure(CompanionVideoFailureCode.TRANSPORT, recoverable = true)

        coordinator.dispatch(CompanionVideoLifecycleEvent.CompanionFailed(oldCompanionLease, failure))
        val videoTransition = coordinator.dispatch(CompanionVideoLifecycleEvent.VideoFailed(oldVideoLease, failure))

        assertEquals(CompanionLifecyclePhase.RECOVERING, videoTransition.state.companion.phase)
        assertEquals(VideoLifecyclePhase.RECOVERING, videoTransition.state.video.phase)
        assertEquals(2, videoTransition.effects.size)
        assertTrue(videoTransition.effects.any { it is CompanionVideoLifecycleEffect.DisconnectVideo })
        assertTrue(videoTransition.effects.any { it is CompanionVideoLifecycleEffect.ConnectVideo })

        val newCompanionLease = videoTransition.state.companion.lease!!
        val newVideoLease = videoTransition.state.video.lease!!
        coordinator.dispatch(CompanionVideoLifecycleEvent.CompanionConnected(newCompanionLease))
        coordinator.dispatch(CompanionVideoLifecycleEvent.VideoConnected(newVideoLease))

        assertEquals(CompanionLifecyclePhase.CONNECTED, coordinator.state.value.companion.phase)
        assertEquals(VideoLifecyclePhase.STREAMING, coordinator.state.value.video.phase)
        assertTrue(coordinator.state.value.fullyOperational)
    }

    @Test
    fun rapidStopStartRejectsRetiredConnectionCallbacks() {
        val coordinator = CompanionVideoLifecycleCoordinator()
        val first = coordinator.dispatch(CompanionVideoLifecycleEvent.StartCompanion)
        val firstLease = first.connectCompanion().lease
        coordinator.dispatch(CompanionVideoLifecycleEvent.StopCompanion)
        val second = coordinator.dispatch(CompanionVideoLifecycleEvent.StartCompanion)
        val secondLease = second.connectCompanion().lease

        assertNotEquals(firstLease, secondLease)
        val stale = coordinator.dispatch(CompanionVideoLifecycleEvent.CompanionConnected(firstLease))
        assertEquals(CompanionLifecyclePhase.CONNECTING, stale.state.companion.phase)
        assertEquals(emptyList(), stale.effects)

        coordinator.dispatch(CompanionVideoLifecycleEvent.CompanionConnected(secondLease))
        assertEquals(CompanionLifecyclePhase.CONNECTED, coordinator.state.value.companion.phase)
    }

    @Test
    fun backgroundReleasesVideoButPreservesIntentAndForegroundRestartsIt() {
        val coordinator = connectedWithVideo()
        val oldVideoLease = coordinator.state.value.video.lease!!
        val background = coordinator.dispatch(CompanionVideoLifecycleEvent.AppBackgrounded)

        assertEquals(CompanionLifecyclePhase.CONNECTED, background.state.companion.phase)
        assertEquals(VideoLifecyclePhase.WAITING_FOR_SURFACE, background.state.video.phase)
        assertTrue(background.state.videoRequested)
        assertTrue(background.effects.contains(CompanionVideoLifecycleEffect.DisconnectVideo(oldVideoLease)))

        val foreground = coordinator.dispatch(CompanionVideoLifecycleEvent.AppForegrounded)
        assertEquals(VideoLifecyclePhase.CONNECTING, foreground.state.video.phase)
        val replacement = foreground.connectVideo().lease
        assertNotEquals(oldVideoLease, replacement)

        coordinator.dispatch(CompanionVideoLifecycleEvent.VideoConnected(replacement))
        assertEquals(VideoLifecyclePhase.STREAMING, coordinator.state.value.video.phase)
        assertEquals(CompanionLifecyclePhase.CONNECTED, coordinator.state.value.companion.phase)
    }

    @Test
    fun authorizationChangeInvalidatesBothLeasesAndOlderEpochCannotReviveThem() {
        val coordinator = connectedWithVideo()
        val oldCompanionLease = coordinator.state.value.companion.lease!!
        val oldVideoLease = coordinator.state.value.video.lease!!

        val revoked = coordinator.dispatch(
            CompanionVideoLifecycleEvent.AuthorizationChanged(epoch = 1, granted = false),
        )
        assertEquals(CompanionLifecyclePhase.DENIED, revoked.state.companion.phase)
        assertEquals(VideoLifecyclePhase.DENIED, revoked.state.video.phase)
        assertFalse(revoked.state.authorized)
        assertEquals(2, revoked.effects.size)

        val stale = coordinator.dispatch(CompanionVideoLifecycleEvent.CompanionConnected(oldCompanionLease))
        assertEquals(CompanionLifecyclePhase.DENIED, stale.state.companion.phase)
        assertEquals(emptyList(), stale.effects)

        coordinator.dispatch(CompanionVideoLifecycleEvent.AuthorizationChanged(epoch = 0, granted = true))
        assertFalse(coordinator.state.value.authorized)
        assertFalse(coordinator.acceptsVideoCallback(oldVideoLease))
    }

    private fun connectedWithVideo(): CompanionVideoLifecycleCoordinator {
        val coordinator = CompanionVideoLifecycleCoordinator()
        val companionStart = coordinator.dispatch(CompanionVideoLifecycleEvent.StartCompanion)
        coordinator.dispatch(
            CompanionVideoLifecycleEvent.CompanionConnected(companionStart.connectCompanion().lease),
        )
        coordinator.dispatch(CompanionVideoLifecycleEvent.SurfaceAttached)
        val videoStart = coordinator.dispatch(CompanionVideoLifecycleEvent.StartVideo)
        coordinator.dispatch(
            CompanionVideoLifecycleEvent.VideoConnected(videoStart.connectVideo().lease),
        )
        assertEquals(VideoLifecyclePhase.STREAMING, coordinator.state.value.video.phase)
        return coordinator
    }

    private fun CompanionVideoLifecycleTransition.connectCompanion(): CompanionVideoLifecycleEffect.ConnectCompanion =
        effects.filterIsInstance<CompanionVideoLifecycleEffect.ConnectCompanion>().single()

    private fun CompanionVideoLifecycleTransition.connectVideo(): CompanionVideoLifecycleEffect.ConnectVideo =
        effects.filterIsInstance<CompanionVideoLifecycleEffect.ConnectVideo>().single()
}
