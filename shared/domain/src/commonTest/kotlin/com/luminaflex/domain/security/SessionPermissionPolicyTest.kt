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
        // Power actions are granted by the FullControl preset.
        assertTrue(permissions.allowsPowerActions())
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
        // Watch-only viewers cannot trigger power actions.
        assertFalse(permissions.allowsPowerActions())
    }

    @Test
    fun denyCarriesReadableReason() {
        val decision = SessionPermissionPolicy.checkInput(SessionPermissions.WatchOnly)
        assertTrue(decision is PermissionDecision.Deny)
        val reason = decision.reason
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

    @Test
    fun powerActionsAreOptInForCustomProfiles() {
        // A fresh custom profile does not grant power actions (fail-closed).
        val restricted = SessionPermissions()
        assertFalse(restricted.allowsPowerActions())
        // Explicitly enabling it allows the action.
        val granted = SessionPermissions(allowPowerActions = true)
        assertTrue(granted.allowsPowerActions())
        val denied = SessionPermissionPolicy.checkPowerAction(restricted)
        assertTrue(denied is PermissionDecision.Deny)
    }
}
