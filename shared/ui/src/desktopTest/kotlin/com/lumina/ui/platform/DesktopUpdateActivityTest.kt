package com.lumina.ui.platform

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopUpdateActivityTest {
    @Test
    fun everyViewerAndSharingProcessMustFinishBeforeAnUpdate() {
        val gate = DesktopUpdateActivity()
        val viewer = assertNotNull(gate.acquire())
        val host = assertNotNull(gate.acquire())
        assertFalse(gate.beginUpdate())
        viewer.close()
        viewer.close() // Disposing twice cannot release another connection.
        assertFalse(gate.beginUpdate())
        host.close()
        assertTrue(gate.beginUpdate())
        assertNull(gate.acquire())
        assertFalse(gate.beginUpdate())
        gate.endUpdate()
        assertNotNull(gate.acquire()).close()
        assertFalse(gate.busy.value)
    }

    @Test
    fun aFailedOrCancelledCheckReleasesItsReservation() {
        val gate = DesktopUpdateActivity()
        assertTrue(gate.beginUpdate())
        assertTrue(gate.busy.value)
        gate.endUpdate()
        gate.endUpdate()
        assertFalse(gate.busy.value)
        assertNotNull(gate.acquire()).close()
    }
}
