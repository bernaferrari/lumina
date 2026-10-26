package com.lumina.ui.components.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_reconnecting
import com.lumina.ui.res.sui_connecting_to_your_computer
import com.lumina.ui.res.sui_native_video_connecting
import com.lumina.ui.res.sui_native_video_turned_off
import com.lumina.ui.res.sui_native_video_updating
import com.lumina.ui.res.sui_substate_connection_interrupted
import com.lumina.ui.res.sui_substate_video_interrupted
import com.lumina.ui.text.assertText
import kotlin.test.Test
import kotlin.test.assertNull

class NativeDeckVideoStatusTest {
    private fun video(
        phase: ConnectionStatus = ConnectionStatus.CONNECTED,
        live: Boolean = true,
        enabled: Boolean = true,
        changing: Boolean = false,
    ) = NativeDeckVideo(
        enabled = enabled, changing = changing, live = live, connected = phase == ConnectionStatus.CONNECTED, error = null,
        width = 1920, height = 1080, touchMode = false, audioSupported = false, audioEnabled = false,
        onEnabledChange = {}, onTouchModeChange = {}, onFit = {}, onToggleAudio = {}, surface = {},
        connectionStatus = phase,
    )

    @Test fun headerDistinguishesInitialConnectionRecoveryAndTerminalLoss() {
        for (phase in listOf(ConnectionStatus.CONNECTING, ConnectionStatus.NEGOTIATING)) {
            assertText(Res.string.sui_connecting_to_your_computer, video(phase).status)
        }
        assertText(Res.string.session_reconnecting, video(ConnectionStatus.RECONNECTING).status)
        for (phase in listOf(ConnectionStatus.ERROR, ConnectionStatus.DISCONNECTED)) {
            assertText(Res.string.sui_substate_connection_interrupted, video(phase).status)
        }
    }

    @Test fun headerReportsStallsWithoutConfusingPausedOrStartingVideo() {
        assertNull(video().status(videoStalled = false))
        assertText(Res.string.sui_substate_video_interrupted, video().status(videoStalled = true))
        assertText(Res.string.sui_native_video_turned_off, video(enabled = false).status(videoStalled = true))
        assertText(Res.string.sui_native_video_updating, video(changing = true).status(videoStalled = true))
        assertText(Res.string.sui_native_video_connecting, video(live = false).status)
    }
}
