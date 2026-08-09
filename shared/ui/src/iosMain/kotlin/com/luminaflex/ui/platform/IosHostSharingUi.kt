package com.luminaflex.ui.platform

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object IosHostSharingUi {
    private val _showOnboarding = MutableStateFlow(false)
    val showOnboarding: StateFlow<Boolean> = _showOnboarding.asStateFlow()

    fun openOnboarding() {
        _showOnboarding.value = true
    }

    fun closeOnboarding() {
        _showOnboarding.value = false
    }
}
