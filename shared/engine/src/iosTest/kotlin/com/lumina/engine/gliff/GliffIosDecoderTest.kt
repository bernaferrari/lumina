@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.lumina.engine.gliff

import com.lumina.domain.model.GliffProfile
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.decode.EncodedVideoPacket
import com.lumina.engine.decode.createOwnedSurfaceDecoder
import com.lumina.engine.platform.GliffPlatform
import com.lumina.engine.rust.FfiException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class GliffIosDecoderTest {
    private val redIdr = hex(
        "000000016742c00ad90426c044000003000400000300083c4899200000000168cb83cb20000001658884057c4628000b8cc700013a18e000360d2727275d75d75d75d75d75d780",
    )

    @Test
    fun invalidProbePortFailsBeforeNetworking() {
        assertFailsWith<IllegalArgumentException> { GliffPlatform.probe("127.0.0.1", 0) }
        assertFailsWith<IllegalArgumentException> { GliffPlatform.probe("127.0.0.1", 65536) }
    }

    @Test
    fun malformedFingerprintFailsBeforeNetworking() {
        val profile = GliffProfile(
            host = "127.0.0.1",
            port = 1,
            username = "unused",
            hostKeyAlgorithm = "ssh-ed25519",
            hostKeyFingerprint = "SHA256:not-base64!",
        )
        assertFailsWith<FfiException> { GliffPlatform.open(profile, password = "unused", width = 64, height = 64) }
    }

    @Test
    fun h264DecoderProducesDistinctOwnedSurfaceIdsAndExactPresentationTimes() = runBlocking {
        data class Decoded(val width: Int, val height: Int, val timestampUs: Long, val owner: Long)
        val decodedA = Channel<Decoded>(Channel.UNLIMITED)
        val decodedB = Channel<Decoded>(Channel.UNLIMITED)
        var ownerA = 0L
        var ownerB = 0L
        val decoderA = createOwnedSurfaceDecoder(
            VideoCodec.H264,
            onRecoveryNeeded = {},
            onDecodedFrame = { frame -> decodedA.trySend(Decoded(frame.width, frame.height, frame.timestampUs, frame.nativeSessionGeneration)) },
            factory = { codec, id, recovery, callback ->
                ownerA = id
                com.lumina.engine.decode.createPlatformVideoDecoder(codec, id, recovery, callback)
            },
        )
        val decoderB = createOwnedSurfaceDecoder(
            VideoCodec.H264,
            onRecoveryNeeded = {},
            onDecodedFrame = { frame -> decodedB.trySend(Decoded(frame.width, frame.height, frame.timestampUs, frame.nativeSessionGeneration)) },
            factory = { codec, id, recovery, callback ->
                ownerB = id
                com.lumina.engine.decode.createPlatformVideoDecoder(codec, id, recovery, callback)
            },
        )
        try {
            assertTrue(ownerA > 0 && ownerB > 0)
            assertTrue(ownerA != ownerB)

            // The first packet is deliberately submitted before any view attaches; the decoder
            // must still decode it and retain the image as the attachment bootstrap.
            decoderA.decode(EncodedVideoPacket(64, 64, 123456, keyframe = true, redIdr))
            decoderB.decode(EncodedVideoPacket(64, 64, 987654, keyframe = true, redIdr))
            val firstA = withTimeout(5_000) { decodedA.receive() }
            val firstB = withTimeout(5_000) { decodedB.receive() }
            assertEquals(Decoded(64, 64, 123456, ownerA), firstA)
            assertEquals(Decoded(64, 64, 987654, ownerB), firstB)

            decoderA.decode(EncodedVideoPacket(64, 64, 222222, keyframe = true, byteArrayOf()))
            assertTrue(decodedA.tryReceive().isFailure)

            decoderA.release()
            decoderB.decode(EncodedVideoPacket(64, 64, 1111111, keyframe = true, redIdr))
            assertEquals(Decoded(64, 64, 1111111, ownerB), withTimeout(5_000) { decodedB.receive() })
        } finally {
            decoderA.release()
            decoderB.release()
        }
    }

    private fun hex(value: String): ByteArray {
        require(value.length % 2 == 0)
        return ByteArray(value.length / 2) { index ->
            value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }
}
