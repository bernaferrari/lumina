package com.lumina.domain.config

import com.lumina.domain.model.LuminaConfig
import kotlin.test.Test
import kotlin.test.assertEquals

class LuminaConfigDefaultsEnvTest {
    @Test
    fun applyUsesEnvWhenSet() {
        val url = LuminaConfigDefaults.envRelayUrl()
        if (url != null) {
            assertEquals(url, LuminaConfigDefaults.apply(LuminaConfig()).connectivity.relayUrl)
        }
    }
}
