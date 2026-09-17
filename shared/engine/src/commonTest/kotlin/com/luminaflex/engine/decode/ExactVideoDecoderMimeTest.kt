package com.luminaflex.engine.decode

import com.luminaflex.domain.model.VideoCodec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ExactVideoDecoderMimeTest {
    @Test fun av1BytesNeverUseAnAvailableH264Decoder() {
        val probed = mutableListOf<String>()
        val error = assertFailsWith<IllegalStateException> {
            exactVideoDecoderMime(VideoCodec.AV1) { mime ->
                probed += mime
                mime == "video/avc"
            }
        }
        assertEquals(listOf("video/av01"), probed)
        assertEquals("This device cannot decode AV1 video", error.message)
    }

    @Test fun av1StaysAv1WhenMultipleDecodersAreAvailable() {
        assertEquals("video/av01", exactVideoDecoderMime(VideoCodec.AV1) { true })
    }

    @Test fun hevcCannotFallBackToAvcOrAv1() {
        assertFailsWith<IllegalStateException> {
            exactVideoDecoderMime(VideoCodec.H265) { it in setOf("video/avc", "video/av01") }
        }
        assertEquals("video/hevc", exactVideoDecoderMime(VideoCodec.H265) { it == "video/hevc" })
    }
}
