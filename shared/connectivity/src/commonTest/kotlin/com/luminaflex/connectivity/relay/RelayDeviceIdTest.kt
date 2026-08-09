package com.luminaflex.connectivity.relay

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RelayDeviceIdTest {
    @Test
    fun acceptsNineDigitDeviceIds() {
        assertTrue(isRelayDeviceId("123456789"))
        assertTrue(isRelayDeviceId(" 987654321 "))
    }

    @Test
    fun rejectsNonRelayIds() {
        assertFalse(isRelayDeviceId("office-mac"))
        assertFalse(isRelayDeviceId("12345678"))
        assertFalse(isRelayDeviceId("1234567890"))
        assertFalse(isRelayDeviceId(""))
    }
}
