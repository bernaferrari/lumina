package com.lumina.ui.security

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppLockSessionTest {
    @Test
    fun nativePagesShareUnlockButBackgroundAndPinChangesInvalidateIt() {
        val session = AppLockSession()
        assertFalse(session.isUnlocked("pin-a"))
        session.unlock("pin-a")
        assertTrue(session.isUnlocked("pin-a"))
        assertFalse(session.isUnlocked("pin-b"))
        session.lock()
        assertFalse(session.isUnlocked("pin-a"))
        assertFalse(AppLockSession().isUnlocked("pin-a"))
    }
}
