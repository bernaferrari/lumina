package com.lumina.ui.security

import com.lumina.ui.res.Res
import com.lumina.ui.res.pio_no_longer_connect_automatically
import com.lumina.ui.res.pio_removing_last_trusted_computer
import kotlin.test.Test
import kotlin.test.assertEquals

class TrustedDeviceRemovalPolicyTest {
    @Test
    fun finalRemovalExplainsThatTheAllowlistBecomesOpen() {
        assertEquals(Res.string.pio_removing_last_trusted_computer, TrustedDeviceRemovalPolicy.message(trustedDeviceCount = 1))
    }

    @Test
    fun ordinaryRemovalExplainsTheDeviceSpecificEffect() {
        assertEquals(
            Res.string.pio_no_longer_connect_automatically,
            TrustedDeviceRemovalPolicy.message(trustedDeviceCount = 2),
        )
    }
}
