package com.luminaflex.domain.security

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SessionPermissionPolicyTest {
    @Test
    fun fullControlAllowsEverythingExceptTunnelByDefault() {
        val permissions = SessionPermissions.FullControl
        assertTrue(permissions.allowsInput())
        assertTrue(permissions.allowsFileTransfer())
        assertTrue(permissions.allowsClipboard())
        assertTrue(SessionPermissionPolicy.checkChat(permissions) is PermissionDecision.Allow)
        // Tunneling is opt-in even for full control.
        assertTrue(SessionPermissionPolicy.checkTunnel(permissions) is PermissionDecision.Deny)
    }

    @Test
    fun watchOnlyDeniesInputFileAndClipboard() {
        val permissions = SessionPermissions.WatchOnly
        assertFalse(permissions.allowsInput())
        assertFalse(permissions.allowsFileTransfer())
        assertFalse(permissions.allowsClipboard())
        assertTrue(permissions.watchOnly)
        // Chat is unaffected by the watch-only preset.
        assertTrue(SessionPermissionPolicy.checkChat(permissions) is PermissionDecision.Allow)
    }

    @Test
    fun denyCarriesReadableReason() {
        val decision = SessionPermissionPolicy.checkInput(SessionPermissions.WatchOnly)
        assertTrue(decision is PermissionDecision.Deny)
        val reason = (decision as PermissionDecision.Deny).reason
        assertTrue(reason.isNotEmpty())
    }

    @Test
    fun customProfileGatesIndependently() {
        // Input disabled but file transfer left on (a "demo with file access" profile).
        val permissions = SessionPermissions(canInput = false)
        assertFalse(permissions.allowsInput())
        assertTrue(permissions.allowsFileTransfer())
        assertFalse(permissions.watchOnly)
    }

    @Test
    fun enablingTunnelIsExplicit() {
        val permissions = SessionPermissions(canTunnel = true)
        assertTrue(SessionPermissionPolicy.checkTunnel(permissions) is PermissionDecision.Allow)
        assertEquals(false, permissions.watchOnly)
    }
}
