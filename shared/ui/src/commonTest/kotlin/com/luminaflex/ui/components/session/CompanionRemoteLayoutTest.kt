package com.luminaflex.ui.components.session

import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals

class CompanionRemoteLayoutTest {
    @Test
    fun phonePortraitUsesStackedSurface() {
        assertEquals(CompanionRemoteLayout.STACKED, companionRemoteLayout(412.dp, 820.dp))
    }

    @Test
    fun roomyLandscapeUsesSplitSurface() {
        assertEquals(CompanionRemoteLayout.SPLIT, companionRemoteLayout(800.dp, 480.dp))
    }

    @Test
    fun shortWideSurfaceKeepsKeysBesideVideo() {
        assertEquals(CompanionRemoteLayout.SPLIT, companionRemoteLayout(800.dp, 320.dp))
    }

    @Test
    fun desktopKeepsKeyboardBelowTheFullWidthVideo() {
        assertEquals(CompanionRemoteLayout.STACKED, companionRemoteLayout(1200.dp, 720.dp))
    }
}
