package com.luminaflex.ui.security

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class TrustedDeviceRemovalPolicyTest {
    @Test
    fun finalRemovalExplainsThatTheAllowlistBecomesOpen() {
        val message = TrustedDeviceRemovalPolicy.message(trustedDeviceCount = 1)

        assertContains(message, "last trusted device")
        assertContains(message, "any device")
    }

    @Test
    fun ordinaryRemovalExplainsTheDeviceSpecificEffect() {
        assertEquals(
            "This device will no longer be allowed to start a session.",
            TrustedDeviceRemovalPolicy.message(trustedDeviceCount = 2),
        )
    }
}
