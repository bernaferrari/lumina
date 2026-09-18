package com.luminaflex.ui.components.session

import androidx.compose.ui.graphics.Color
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SessionControlDeckTest {
    @Test
    fun swipeMovesToNextWorkspace() {
        assertEquals(2, companionWorkspaceTargetIndex(activeIndex = 1, dragDistance = -80f, workspaceCount = 4))
    }

    @Test
    fun swipeMovesToPreviousWorkspace() {
        assertEquals(0, companionWorkspaceTargetIndex(activeIndex = 1, dragDistance = 80f, workspaceCount = 4))
    }

    @Test
    fun shortSwipeAndEdgeSwipeDoNotEmitAction() {
        assertNull(companionWorkspaceTargetIndex(activeIndex = 1, dragDistance = 47f, workspaceCount = 4))
        assertEquals(0, companionWorkspaceTargetIndex(activeIndex = 0, dragDistance = 80f, workspaceCount = 4))
        assertEquals(3, companionWorkspaceTargetIndex(activeIndex = 3, dragDistance = -80f, workspaceCount = 4))
        assertNull(companionWorkspaceTargetIndex(activeIndex = 0, dragDistance = 80f, workspaceCount = 0))
        assertNull(companionWorkspaceTargetIndex(activeIndex = null, dragDistance = -80f, workspaceCount = 4))
    }

    @Test
    fun contrastUsesStandardSrgbTransferCurve() {
        assertEquals(21f, companionContrastRatio(Color.Black, Color.White), absoluteTolerance = 0.01f)
        assertEquals(1f, companionContrastRatio(Color(0xFF777777), Color(0xFF777777)), absoluteTolerance = 0.01f)
    }
}
