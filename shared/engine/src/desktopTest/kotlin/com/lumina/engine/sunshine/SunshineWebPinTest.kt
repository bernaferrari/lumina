package com.lumina.engine.sunshine

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SunshineWebPinTest {
    @Test fun bodyIsEscapedJson() {
        assertEquals("""{"pin":"1234","name":"Lumina \"Mac\""}""", sunshinePinBody("1234", """Lumina "Mac""""))
    }

    @Test fun acceptanceIsReadFromSunshinesAnswer() {
        assertTrue(sunshinePinAccepted("""{"status": true}"""))
        assertTrue(sunshinePinAccepted("""{"status":"true"}"""))
        assertFalse(sunshinePinAccepted("""{"status":false}"""))
    }

    @Test fun badInputIsRejectedBeforeAnyRequest() = runBlocking {
        assertTrue(sunshineSubmitPin("bad host/", "u", "p", "1234", "Lumina").isFailure)
        assertTrue(sunshineSubmitPin("omarchy", "u", "p", "12ab", "Lumina").isFailure)
    }
}
