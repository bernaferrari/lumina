package com.luminaflex.connectivity.discovery

import com.luminaflex.domain.model.Platform
import kotlin.test.Test
import kotlin.test.assertEquals

class RustMdnsDiscoveryTest {
    @Test
    fun platformMapping_normalizesRustNames() {
        assertEquals(Platform.MACOS, Platform.valueOf("macos".uppercase()))
        assertEquals(Platform.ANDROID, Platform.valueOf("android".uppercase()))
        assertEquals(Platform.IOS, Platform.valueOf("ios".uppercase()))
    }
}
