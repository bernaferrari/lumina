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

    @Test
    fun relayUrlCompletionCannotSkipTheRelayCredentialsStepWhenTheListChanges() {
        val before =
            HostOnboardingPolicy.steps(
                needsRelayUrl = true,
                hasRelay = false,
                needsPin = false,
                needsPermissions = true,
            )
        val after =
            HostOnboardingPolicy.steps(
                needsRelayUrl = false,
                hasRelay = true,
                needsPin = false,
                needsPermissions = true,
            )

        assertEquals(HostOnboardingStep.Relay, HostOnboardingPolicy.nextAfter(HostOnboardingStep.RelayUrlSetup, before))
        assertEquals(HostOnboardingStep.Relay, HostOnboardingPolicy.resolve(HostOnboardingStep.Relay, after))
    }

    @Test
    fun removedPinStepResolvesToTheNextAvailableRequirement() {
        val after =
            HostOnboardingPolicy.steps(
                needsRelayUrl = false,
                hasRelay = false,
                needsPin = false,
                needsPermissions = true,
            )

        assertEquals(HostOnboardingStep.Permissions, HostOnboardingPolicy.resolve(HostOnboardingStep.PinSetup, after))
        assertEquals(HostOnboardingStep.Permissions, HostOnboardingPolicy.nextAfter(HostOnboardingStep.PinSetup, after))
    }
}
