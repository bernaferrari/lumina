package com.luminaflex.ui.components

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MachineEditorValidationTest {
    @Test
    fun portsMustBeWithinTcpRange() {
        assertNull(MachineEditorValidation.port("0"))
        assertNull(MachineEditorValidation.port("65536"))
        assertNull(MachineEditorValidation.port("not-a-port"))
        assertTrue(MachineEditorValidation.port("3389") == 3389)
    }

    @Test
    fun enabledSshMustBeComplete() {
        assertFalse(
            MachineEditorValidation.canSaveRdp("pc.local", "user", "3389", true, "", "", "22"),
        )
        assertTrue(
            MachineEditorValidation.canSaveRdp("pc.local", "user", "3389", true, "ssh.local", "user", "22"),
        )
        assertFalse(
            MachineEditorValidation.canSaveVnc("mac.local", "5900", true, "ssh.local", "", "22"),
        )
    }
}
