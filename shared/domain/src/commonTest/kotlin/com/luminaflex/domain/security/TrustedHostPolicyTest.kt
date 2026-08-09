package com.luminaflex.domain.security

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrustedHostPolicyTest {
    @Test
    fun emptyTrustedListAllowsAnyHost() {
        assertTrue(TrustedHostPolicy.isAllowed("office-mac", emptyList()))
    }

    @Test
    fun trustedListBlocksUnknownHosts() {
        val trusted = listOf("office-mac", "home-pc")
        assertTrue(TrustedHostPolicy.isAllowed("office-mac", trusted))
        assertTrue(TrustedHostPolicy.isAllowed("HOME-PC", trusted))
        assertFalse(TrustedHostPolicy.isAllowed("cafe-laptop", trusted))
    }

    @Test
    fun verifyOrThrowRaisesForUntrustedHost() {
        assertFailsWith<UntrustedHostException> {
            TrustedHostPolicy.verifyOrThrow("unknown", listOf("trusted-only"))
        }
    }
}
