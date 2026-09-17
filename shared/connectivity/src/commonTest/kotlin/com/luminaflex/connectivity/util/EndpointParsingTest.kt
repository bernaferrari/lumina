package com.luminaflex.connectivity.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EndpointParsingTest {
    @Test
    fun formatsAndParsesIpv6WithoutConfusingColonsForPorts() {
        assertEquals("[fd7a:115c:a1e0::1]:4433", formatHostPort("fd7a:115c:a1e0::1", 4433))
        assertEquals(HostPort("fd7a:115c:a1e0::1", 4433), parseHostPort("[fd7a:115c:a1e0::1]:4433", 4433))
        assertEquals(HostPort("fd7a:115c:a1e0::1", 4433), parseHostPort("fd7a:115c:a1e0::1", 4433))
        assertNull(parseHostPort("[fd7a:115c:a1e0::1]oops", 4433))
        assertNull(parseHostPort("host:0", 4433))
        assertNull(parseHostPort("[fd7a:115c:a1e0:::1]:4433", 4433))
        assertNull(parseHostPort("[]:4433", 4433))
        assertNull(parseHostPort("[host]:4433", 4433))
        assertNull(parseHostPort("host", 0))
        assertNull(parsePreconnectEntry("desk:host:99999", 4433))
        assertNull(parseHostPort("host:65536", 4433))
        assertNull(parseHostPort("[fd7a:115c:a1e0::1", 4433))
    }

    @Test
    fun parsesBracketedIpv6PreconnectEntriesBeforeLegacyNameSyntax() {
        assertEquals(
            PreconnectEntry("preconnect_fd7a:115c:a1e0::1", "fd7a:115c:a1e0::1", "fd7a:115c:a1e0::1", 4433),
            parsePreconnectEntry("[fd7a:115c:a1e0::1]:4433", 4433),
        )
        assertEquals(
            PreconnectEntry("preconnect_fd7a:115c:a1e0::1", "fd7a:115c:a1e0::1", "fd7a:115c:a1e0::1", 4433),
            parsePreconnectEntry("fd7a:115c:a1e0::1", 4433),
        )
        assertNull(parsePreconnectEntry("[fd7a:115c:a1e0::1]:0", 4433))
    }
}
