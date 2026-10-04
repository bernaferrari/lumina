package com.lumina.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopInvitationInstanceTest {
    @Test
    fun acceptsOnlySupportedInvitationRoutesWithoutChangingTheirContents() {
        listOf(
            "lumina://connect?deviceId=fixture&supportCode=fixture-only",
            "LUMINA://CONNECT?deviceId=fixture&relayUrl=https%3A%2F%2Fexample.invalid",
            "lumina://host?data=fixture-only",
        ).forEach { assertEquals(it, DesktopInvitationInstance.parseDesktopInvitation(it)) }
    }

    @Test
    fun rejectsOtherRoutesUnboundedArgumentsAndRawControlCharacters() {
        listOf(
            "https://example.invalid/",
            "lumina://connect",
            "lumina://connect/other?deviceId=fixture",
            "lumina://connect@other?deviceId=fixture",
            "lumina://connect:443?deviceId=fixture",
            "lumina://settings?data=fixture-only",
            "lumina://connect?bad=%xy",
            "lumina://connect?code=one\nexecute",
            "lumina://connect?code=two words",
            "lumina://connect?data=${"a".repeat(16 * 1024)}",
        ).forEach { assertNull(DesktopInvitationInstance.parseDesktopInvitation(it)) }
    }
}
