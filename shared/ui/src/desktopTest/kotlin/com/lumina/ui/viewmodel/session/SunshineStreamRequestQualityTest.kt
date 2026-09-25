package com.lumina.ui.viewmodel.session

import com.lumina.domain.model.StreamQualityPreset
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.model.StreamingSettings
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * RVW-C: Sunshine stream starts must carry the session's resolved quality
 * profile instead of SunshineStreamRequest's 1280×720@30fps/6000kbps defaults.
 */
class SunshineStreamRequestQualityTest {
    @Test fun requestCarriesTheConfiguredProfileVerbatim() {
        val request = buildSunshineStreamRequest(
            profile = StreamQualityProfiles.Sharp4K,
            host = "studio.local",
            identityJson = "{\"cert\":\"client\"}",
            codec = "hevc",
        )
        assertEquals("studio.local", request.host)
        assertEquals("{\"cert\":\"client\"}", request.identityJson)
        assertEquals("hevc", request.codec)
        assertEquals(3840, request.width)
        assertEquals(2160, request.height)
        assertEquals(60, request.fps)
        assertEquals(25_000, request.bitrateKbps)
    }

    @Test fun resolvedStreamingSettingsFlowIntoTheRequest() {
        val resolved = StreamQualityProfiles.resolve(StreamingSettings(qualityPreset = StreamQualityPreset.SHARP_4K))
        val request = buildSunshineStreamRequest(resolved, "host", "identity", "av1")
        assertEquals(3840, request.width)
        assertEquals(2160, request.height)
        assertEquals(60, request.fps)
        assertEquals(25_000, request.bitrateKbps)
    }

    @Test fun defaultSettingsBeatTheOldHardcodedStreamDefaults() {
        // The pre-fix request was 1280×720@30fps/6000kbps for every quality
        // setting; even the default AUTO profile must override all four.
        val request = buildSunshineStreamRequest(StreamQualityProfiles.resolve(StreamingSettings()), "host", "identity", "h264")
        assertEquals(1920, request.width)
        assertEquals(1080, request.height)
        assertEquals(60, request.fps)
        assertEquals(12_000, request.bitrateKbps)
    }
}
