package com.lumina.engine.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HostServiceStartsTest {
    @Test
    fun aLateStopAndProjectionCallbackKeepTheReplacementHostAlive() {
        val starts = HostServiceStarts()
        starts.delivered(1)
        starts.accept(1)
        starts.delivered(2)
        assertTrue(starts.acceptStop(2, previousOwner = 1))

        starts.delivered(3)
        starts.accept(3)
        assertFalse(starts.finishIfCurrent(1) { error("Retired projection cannot stop the service") })
        assertFalse(starts.finishIfCurrent(2) { error("Older stop cannot remove the foreground host") })

        starts.delivered(4)
        assertFalse(starts.acceptStop(4, previousOwner = 1))
        assertEquals(3, starts.owner)
        assertFalse(starts.finishIfCurrent(3) { false })
        assertEquals(3, starts.owner)
        assertTrue(starts.finishIfCurrent(3) { delivery -> delivery == 4 })
        assertEquals(0, starts.owner)
    }
}
