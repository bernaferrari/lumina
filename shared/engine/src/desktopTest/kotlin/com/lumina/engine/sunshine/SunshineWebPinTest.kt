package com.lumina.engine.sunshine

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue

class SunshineWebPinTest {
    @Test fun badInputIsRejectedBeforeAnyRequest() = runBlocking {
        assertTrue(sunshineSubmitPin("bad host/", "u", "p", "1234", "Lumina").isFailure)
        assertTrue(sunshineSubmitPin("omarchy", "u", "p", "12ab", "Lumina").isFailure)
    }

    /**
     * N01: no platform may send Sunshine credentials to the web PIN API — the
     * intended server cannot be authenticated first (self-signed certificate,
     * no verified enrollment), so the helper must refuse before any request.
     */
    @Test fun credentialsAreNeverSentToTheWebPinApi() = runBlocking {
        val result = sunshineSubmitPin("omarchy", "user", "secret", "1234", "Lumina")
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is UnsupportedOperationException)
    }
}
