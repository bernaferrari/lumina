package com.luminaflex.domain.config

import com.luminaflex.domain.model.LuminaConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LuminaConfigDefaultsTest {
    @Test
    fun applyLeavesConfigWhenEnvUnset() {
        val base = LuminaConfig()
        val applied = LuminaConfigDefaults.apply(base)
        assertNull(applied.connectivity.relayUrl)
    }
}