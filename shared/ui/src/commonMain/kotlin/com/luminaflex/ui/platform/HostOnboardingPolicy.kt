package com.luminaflex.ui.platform

internal enum class HostOnboardingStep {
    RelayUrlSetup,
    Relay,
    PinSetup,
    Permissions,
    Ready,
}

/** Pure wizard-state policy shared by every host platform. */
internal object HostOnboardingPolicy {
    fun steps(needsRelayUrl: Boolean, hasRelay: Boolean, needsPin: Boolean, needsPermissions: Boolean): List<HostOnboardingStep> =
        buildList {
            if (needsRelayUrl) add(HostOnboardingStep.RelayUrlSetup)
            if (needsRelayUrl || hasRelay) add(HostOnboardingStep.Relay)
            if (needsPin) add(HostOnboardingStep.PinSetup)
            if (needsPermissions) add(HostOnboardingStep.Permissions)
            add(HostOnboardingStep.Ready)
        }

    fun continueEnabled(
        step: HostOnboardingStep,
        relayBusy: Boolean,
        relayDeviceId: String?,
        relayUrlValid: Boolean,
        canSetPin: Boolean,
        permissionSatisfied: Boolean,
        canRequestPermission: Boolean,
    ): Boolean = when (step) {
        HostOnboardingStep.Relay -> !relayBusy && !relayDeviceId.isNullOrBlank()
        HostOnboardingStep.RelayUrlSetup -> relayUrlValid && !relayBusy
        HostOnboardingStep.PinSetup -> canSetPin
        HostOnboardingStep.Permissions -> permissionSatisfied || canRequestPermission
        HostOnboardingStep.Ready -> true
    }

    fun resolve(current: HostOnboardingStep, steps: List<HostOnboardingStep>): HostOnboardingStep = when {
        current in steps -> current
        else -> nextAfter(current, steps)
    }

    fun nextAfter(current: HostOnboardingStep, steps: List<HostOnboardingStep>): HostOnboardingStep = steps.firstOrNull {
        it.ordinal > current.ordinal
    }
        ?: steps.lastOrNull { it.ordinal < current.ordinal }
        ?: HostOnboardingStep.Ready

    fun previousBefore(current: HostOnboardingStep, steps: List<HostOnboardingStep>): HostOnboardingStep = steps.lastOrNull {
        it.ordinal < current.ordinal
    } ?: current
}
