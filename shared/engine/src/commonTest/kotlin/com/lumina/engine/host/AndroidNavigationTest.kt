package com.lumina.engine.host

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AndroidNavigationTest {
    private fun action(code: Int, pressed: Boolean = true): AndroidNavigation? {
        val command = parseRemoteInput("""{"type":"key","code":$code,"pressed":$pressed}""")
        return (command as RemoteInputCommand.Key).androidNavigation()
    }

    @Test
    fun onlyNavigationKeyDownsTriggerGlobalActions() {
        assertNull(action(187)) // Equal
        assertNull(action(16)) // Shift + Equal
        assertNull(action(187))
        assertNull(action(187, false))
        assertNull(action(16, false))
        assertNull(action(91)) // Left Meta is a modifier
        assertNull(action(3))
        assertNull(action(4))
        assertEquals(AndroidNavigation.BACK, action(27))
        assertEquals(AndroidNavigation.HOME, action(36))
        assertEquals(AndroidNavigation.RECENTS, action(93))
        for (code in listOf(27, 36, 93)) assertNull(action(code, false))
    }
}
