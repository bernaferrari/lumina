package com.lumina.ui.components.session

import androidx.compose.ui.unit.IntSize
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

    @Test
    fun immersiveKeyboardOpensOverThePictureEvenInShortLandscape() {
        assertEquals(CompanionRemoteLayout.STACKED, companionRemoteKeyboardLayout(true, 800.dp, 320.dp))
    }

    @Test
    fun keyboardStillSplitsShortLandscapeOutsideFullScreen() {
        assertEquals(CompanionRemoteLayout.SPLIT, companionRemoteKeyboardLayout(false, 800.dp, 320.dp))
    }

    @Test
    fun sunshineFrameFitsTheHeightBeforePlacingItsKeyboardDock() {
        assertEquals(IntSize(2133, 1199), fitCompanionVideo(2500, 1200, 16f / 9f))
        assertEquals(IntSize(390, 219), fitCompanionVideo(390, 700, 16f / 9f))
    }
}
