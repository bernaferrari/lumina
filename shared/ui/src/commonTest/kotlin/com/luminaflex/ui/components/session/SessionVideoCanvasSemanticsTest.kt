package com.luminaflex.ui.components.session

import com.luminaflex.domain.model.ConnectionStatus
import com.luminaflex.domain.model.RemotePointerMode
import kotlin.test.Test
import kotlin.test.assertEquals

class SessionVideoCanvasSemanticsTest {
    @Test
    fun disconnectedVideoExplainsWhyInputIsUnavailable() {
        assertEquals(
            "Unavailable: Session is disconnected.",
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
            "View-only remote desktop. Remote input is disabled.",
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
            "Interactive remote desktop. Direct touch input is enabled.",
            sessionVideoStateDescription(
                connectionStatus = ConnectionStatus.CONNECTED,
                remoteInputEnabled = true,
                pointerMode = RemotePointerMode.ABSOLUTE,
                hasFrame = true,
            ),
        )
        assertEquals(
            "Interactive remote desktop. Trackpad input is enabled.",
            sessionVideoStateDescription(
                connectionStatus = ConnectionStatus.CONNECTED,
                remoteInputEnabled = true,
                pointerMode = RemotePointerMode.TRACKPAD,
                hasFrame = true,
            ),
        )
    }
}
