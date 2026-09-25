package com.lumina.domain.config

import com.lumina.domain.model.LuminaConfig
import kotlin.test.Test
import kotlin.test.assertNull

class LuminaConfigDefaultsTest {
    @Test
    fun applyLeavesConfigWhenEnvUnset() {
        val base = LuminaConfig()
        val applied = LuminaConfigDefaults.apply(base)
        assertNull(applied.connectivity.relayUrl)
    }
}
