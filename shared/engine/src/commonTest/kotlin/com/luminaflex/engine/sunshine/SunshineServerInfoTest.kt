package com.luminaflex.engine.sunshine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SunshineServerInfoTest {
    @Test
    fun parsesIdentityCapabilitiesAndPairHint() {
        val result = parseSunshineServerInfo(
            """<root status_code='200'><hostname>omarchy &amp; lab</hostname><uniqueid>123</uniqueid><PairStatus>1</PairStatus><ServerCodecModeSupport>7</ServerCodecModeSupport><unknown>ignore me</unknown></root>""",
        ).getOrThrow()
        assertEquals("omarchy & lab", result.name)
        assertEquals("123", result.uniqueId)
        assertEquals(true, result.pairedHint)
        assertEquals(7u, result.serverCodecModeSupport)
    }

    @Test
    fun rejectsEntitiesAndOversizedResponses() {
        assertTrue(parseSunshineServerInfo("<!DOCTYPE root [<!ENTITY x SYSTEM 'file:///etc/passwd'>]><root/>").isFailure)
        assertTrue(parseSunshineServerInfo("x".repeat(MAX_SERVERINFO_BYTES + 1)).isFailure)
    }

    @Test
    fun rejectsUnsafeEndpoints() {
        assertFailsWith<IllegalArgumentException> { SunshineEndpoint("http://127.0.0.1") }
        assertFailsWith<IllegalArgumentException> { SunshineEndpoint("127.0.0.1/path") }
        assertEquals("http://127.0.0.1:47989/serverinfo", SunshineEndpoint("127.0.0.1").httpUrl())
        assertEquals("http://[::1]:47989/serverinfo", SunshineEndpoint("::1").httpUrl())
        assertFailsWith<IllegalArgumentException> { SunshineEndpoint("[::1") }
    }

    @Test
    fun requiresSuccessfulRootStatusAndKnownFields() {
        assertTrue(parseSunshineServerInfo("<root status_code='500'><hostname>x</hostname></root>").isFailure)
        assertTrue(parseSunshineServerInfo("<root status_code='200'><hostname>x</hostname><uniqueid>u</uniqueid></root>").isFailure)
    }
}
