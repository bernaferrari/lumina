package com.lumina.engine.gliff

import com.lumina.domain.model.GliffProfile
import com.lumina.engine.platform.GliffPlatform
import com.lumina.engine.platform.checkedGliffDimension
import com.lumina.engine.platform.checkedGliffPort
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class GliffEndpointValidationTest {
    @Test
    fun invalidProbePortsFailBeforeNetworking() {
        for (port in listOf(-1, 0, 65536, 65558)) {
            assertFailsWith<IllegalArgumentException> { GliffPlatform.probe("127.0.0.1", port) }
        }
    }

    @Test
    fun invalidOpenPortsFailBeforeNetworking() {
        for (port in listOf(-1, 0, 65536, 65558)) {
            assertFailsWith<IllegalArgumentException> {
                GliffPlatform.open(profile(port), password = "unused", width = 64, height = 64)
            }
        }
    }

    @Test
    fun invalidOpenDimensionsFailBeforeNetworking() {
        for ((width, height) in listOf(0 to 64, 64 to -1, 4097 to 64, 64 to 4097)) {
            assertFailsWith<IllegalArgumentException> {
                GliffPlatform.open(profile(port = 1), password = "unused", width = width, height = height)
            }
        }
    }

    @Test
    fun validEndpointConversionBoundaries() {
        assertEquals(1.toUShort(), checkedGliffPort(1))
        assertEquals(65535.toUShort(), checkedGliffPort(65535))
        assertEquals(1.toUInt(), checkedGliffDimension(1))
        assertEquals(4096.toUInt(), checkedGliffDimension(4096))
    }

    private fun profile(port: Int) = GliffProfile(
        host = "127.0.0.1",
        port = port,
        username = "unused",
        hostKeyAlgorithm = "ed25519",
        hostKeyFingerprint = "SHA256:not-base64!",
    )
}
