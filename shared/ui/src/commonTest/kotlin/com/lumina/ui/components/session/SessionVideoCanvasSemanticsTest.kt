package com.lumina.ui.components.session

import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.RemotePointerMode
import com.lumina.ui.res.Res
import com.lumina.ui.res.sui_video_state_direct_touch
import com.lumina.ui.res.sui_video_state_disconnected
import com.lumina.ui.res.sui_video_state_trackpad
import com.lumina.ui.res.sui_video_state_view_only
import kotlin.test.Test
import kotlin.test.assertEquals

class SessionVideoCanvasSemanticsTest {
    @Test
    fun disconnectedVideoExplainsWhyInputIsUnavailable() {
        assertEquals(
            Res.string.sui_video_state_disconnected,
            sessionVideoStateDescription(
                connectionStatus = ConnectionStatus.DISCONNECTED,
                remoteInputEnabled = false,
                pointerMode = RemotePointerMode.TRACKPAD,
                hasFrame = false,
            ),
        )
    }

    @Test
    fun connectedWatchOnlyVideoReportsViewOnlyState() {
        assertEquals(
            Res.string.sui_video_state_view_only,
            sessionVideoStateDescription(
                connectionStatus = ConnectionStatus.CONNECTED,
                remoteInputEnabled = false,
                pointerMode = RemotePointerMode.ABSOLUTE,
                hasFrame = true,
            ),
        )
    }

    @Test
    fun connectedVideoNamesTheActivePointerMode() {
        assertEquals(
            Res.string.sui_video_state_direct_touch,
            sessionVideoStateDescription(
                connectionStatus = ConnectionStatus.CONNECTED,
                remoteInputEnabled = true,
                pointerMode = RemotePointerMode.ABSOLUTE,
                hasFrame = true,
            ),
        )
        assertEquals(
            Res.string.sui_video_state_trackpad,
            sessionVideoStateDescription(
                connectionStatus = ConnectionStatus.CONNECTED,
                remoteInputEnabled = true,
                pointerMode = RemotePointerMode.TRACKPAD,
                hasFrame = true,
            ),
        )
    }
}
