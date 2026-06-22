package com.luminaflex.engine.rust

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RustBridgeErrorMappingTest {
    @Test
    fun humanizeFfiFailure_maps_common_cases() {
        assertEquals(
            "Host certificate is not trusted",
            RustBridgeErrorMapping.humanizeFfiFailure("cert trust failed"),
        )
        assertEquals("Connection timed out", RustBridgeErrorMapping.humanizeFfiFailure("timeout waiting"))
        assertEquals("Rust engine error", RustBridgeErrorMapping.humanizeFfiFailure(null))
    }

    @Test
    fun isReconnectableFailure_detects_transient_errors() {
        assertTrue(RustBridgeErrorMapping.isReconnectableFailure("connection reset by peer"))
        assertFalse(RustBridgeErrorMapping.isReconnectableFailure("invalid password"))
    }
}
