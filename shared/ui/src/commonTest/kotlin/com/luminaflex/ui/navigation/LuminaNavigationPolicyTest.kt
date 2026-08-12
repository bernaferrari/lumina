package com.luminaflex.ui.navigation

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LuminaNavigationPolicyTest {
    @Test
    fun duplicateSessionEventDoesNotPushTheSameRouteTwice() {
        assertFalse(
            LuminaNavigationPolicy.shouldOpenSession(
                current = LuminaSessionRoute("host-1"),
                hostId = "host-1",
            ),
        )
        assertTrue(
            LuminaNavigationPolicy.shouldOpenSession(
                current = LuminaSessionRoute("host-1"),
                hostId = "host-2",
            ),
        )
    }

    @Test
    fun escapeIsReservedForRemoteSessionInput() {
        assertFalse(LuminaNavigationPolicy.desktopEscapeNavigatesBack(LuminaSessionRoute("host-1")))
        assertTrue(LuminaNavigationPolicy.desktopEscapeNavigatesBack(LuminaAddressBookRoute))
    }

    @Test
    fun onlyPoppingASessionRunsTheSessionReturnLifecycle() {
        assertTrue(LuminaNavigationPolicy.returnsFromSession(LuminaSessionRoute("host-1")))
        assertFalse(LuminaNavigationPolicy.returnsFromSession(LuminaAddressBookRoute))
        assertFalse(LuminaNavigationPolicy.returnsFromSession(LuminaSettingsRoute))
        assertFalse(LuminaNavigationPolicy.returnsFromSession(LuminaSettingsDetailRoute("security")))
    }
}
