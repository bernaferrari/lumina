package com.lumina.engine.gliff

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GliffKeyMappingTest {
    @Test
    fun mapsViewerKeysToLinuxPhysicalKeys() {
        assertEquals(30, windowsKeyToEvdev(65)) // A
        assertEquals(44, windowsKeyToEvdev(90)) // Z
        assertEquals(2, windowsKeyToEvdev(49)) // 1
        assertEquals(11, windowsKeyToEvdev(48)) // 0
        assertEquals(29, windowsKeyToEvdev(17)) // Ctrl
        assertEquals(105, windowsKeyToEvdev(37)) // Left
        assertEquals(87, windowsKeyToEvdev(122)) // F11
        assertNull(windowsKeyToEvdev(-1))
    }
}
