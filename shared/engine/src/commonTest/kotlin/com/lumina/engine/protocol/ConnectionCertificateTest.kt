package com.lumina.engine.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ConnectionCertificateTest {
    @Test fun pairedIdentityOverridesConfiguredCertificate() {
        assertEquals(
            "paired.der",
            connectionCertificatePath("paired-certificate", "default.der") {
                assertEquals("paired-certificate", it)
                "paired.der"
            },
        )
    }

    @Test fun invalidPairedIdentityCannotFallBackToDefault() {
        assertFailsWith<IllegalArgumentException> {
            connectionCertificatePath("invalid", "default.der") { null }
        }
    }

    @Test fun configuredIdentityRemainsSupportedWithoutPairing() {
        assertEquals("default.der", connectionCertificatePath(null, "default.der") { error("Unexpected staging") })
    }
}
