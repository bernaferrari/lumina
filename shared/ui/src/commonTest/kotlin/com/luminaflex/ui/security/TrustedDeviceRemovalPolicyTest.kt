package com.luminaflex.ui.security

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

class TrustedDeviceRemovalPolicyTest {
    @Test
    fun finalRemovalExplainsThatTheAllowlistBecomesOpen() {
        val message = TrustedDeviceRemovalPolicy.message(trustedDeviceCount = 1)

        assertContains(message, "last trusted computer")
        assertContains(message, "any computer")
    }

    @Test
    fun ordinaryRemovalExplainsTheDeviceSpecificEffect() {
        assertEquals(
            "This app will no longer connect to this computer automatically.",
            TrustedDeviceRemovalPolicy.message(trustedDeviceCount = 2),
        )
    }
}
