package com.lumina.ui.components

import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarVisuals
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LuminaSnackbarDismissTest {
    @Test fun closeControlPreservesTimedDismissalAndActionCallbacks() {
        var dismissals = 0
        var actions = 0
        val original = object : SnackbarData {
            override val visuals = object : SnackbarVisuals {
                override val message = "Request sent"
                override val actionLabel = "Undo"
                override val withDismissAction = false
                override val duration = SnackbarDuration.Short
            }
            override fun dismiss() {
                dismissals++
            }
            override fun performAction() {
                actions++
            }
        }
        val notice = original.withDismissControl()
        assertTrue(notice.visuals.withDismissAction)
        assertEquals(SnackbarDuration.Short, notice.visuals.duration)
        assertEquals("Request sent", notice.visuals.message)
        assertEquals("Undo", notice.visuals.actionLabel)
        notice.dismiss()
        notice.performAction()
        assertEquals(1, dismissals)
        assertEquals(1, actions)
    }
}
