package com.luminaflex.ui.screens

import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class HostAccessPolicyValidationTest {
    @Test
    fun acceptsEmptyIpv4AndIpv6RangeLists() {
        assertNull(HostAccessPolicyValidation.error(""))
        assertNull(HostAccessPolicyValidation.error("192.168.1.0/24, 10.0.0.0/8"))
        assertNull(HostAccessPolicyValidation.error("2001:db8::/32"))
    }

    @Test
    fun rejectsMalformedAddressesAndPrefixes() {
        assertNotNull(HostAccessPolicyValidation.error("192.168.1.999/24"))
        assertNotNull(HostAccessPolicyValidation.error("192.168.1.0/33"))
        assertNotNull(HostAccessPolicyValidation.error("not-an-address"))
        assertNotNull(HostAccessPolicyValidation.error("2001:db8::/129"))
    }
}
