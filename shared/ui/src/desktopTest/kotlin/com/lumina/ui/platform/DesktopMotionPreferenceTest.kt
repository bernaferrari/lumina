package com.lumina.ui.platform

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopMotionPreferenceTest {
    @Test fun readsOnlyKdeAnimationSetting() {
        assertTrue(DesktopMotionPreference.kdeReducedMotion("[KDE]\nAnimationDurationFactor=0"))
        assertFalse(DesktopMotionPreference.kdeReducedMotion("[Other]\nAnimationDurationFactor=0"))
        assertFalse(DesktopMotionPreference.kdeReducedMotion("[KDE]\nAnimationDurationFactor=1"))
    }
}
