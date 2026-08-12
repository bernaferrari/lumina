package com.luminaflex.ui.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HostOnboardingPolicyTest {
    @Test
    fun completedRequirementsDisappearFromTheWizard() {
        assertEquals(
            listOf(HostOnboardingStep.Permissions, HostOnboardingStep.Ready),
            HostOnboardingPolicy.steps(
                needsRelayUrl = false,
                hasRelay = false,
                needsPin = false,
                needsPermissions = true,
            ),
        )
    }

    @Test
    fun permissionStepDoesNotAdvanceUntilPermissionIsSatisfied() {
        assertTrue(
            HostOnboardingPolicy.continueEnabled(
                step = HostOnboardingStep.Permissions,
                relayBusy = false,
                relayDeviceId = null,
                relayUrlValid = false,
                canSetPin = false,
                permissionSatisfied = false,
                canRequestPermission = true,
            ),
        )
        assertFalse(
            HostOnboardingPolicy.continueEnabled(
                step = HostOnboardingStep.Permissions,
                relayBusy = false,
                relayDeviceId = null,
                relayUrlValid = false,
                canSetPin = false,
                permissionSatisfied = false,
                canRequestPermission = false,
            ),
        )
    }
}
