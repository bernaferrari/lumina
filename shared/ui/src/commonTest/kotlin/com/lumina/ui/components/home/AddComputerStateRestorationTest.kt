package com.lumina.ui.components.home

import androidx.compose.runtime.saveable.SaverScope
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AddComputerStateRestorationTest {
    @Test fun restoringGliffKeepsTheServiceFormOpen() {
        val state = AddComputerFlowState()
        state.show(services = true)
        state.openGliff()
        val saved = with(AddComputerFlowState.Saver) { SaverScope { true }.save(state) }
        val restored = assertNotNull(AddComputerFlowState.Saver.restore(assertNotNull(saved)))
        assertTrue(restored.gliffOpen)
        assertFalse(restored.open)
        assertFalse(restored.rdpOpen)
        assertFalse(restored.vncOpen)
    }
}
