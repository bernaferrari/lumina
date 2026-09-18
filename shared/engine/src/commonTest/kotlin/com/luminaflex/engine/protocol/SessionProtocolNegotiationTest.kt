package com.luminaflex.engine.protocol

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SessionProtocolNegotiationTest {
    @Test
    fun legacyControlOnlyIntentMapsToVersionOne() {
        val result = SessionProtocolNegotiation.parseIntent(Fixtures.LEGACY_CONTROL_ONLY)
        val parsed = assertIs<SessionIntentParseResult.Supported>(result).intent

        assertEquals(SessionProtocol.CURRENT_VERSION, parsed.protocolVersion)
        assertEquals(setOf(SessionFeature.CONTROL_ONLY), parsed.features)
        assertTrue(parsed.legacyWire)
    }

    @Test
    fun legacyVideoIntentRemainsEncodableForOldPeers() {
        val result = SessionProtocolNegotiation.parseIntent(Fixtures.LEGACY_VIDEO)
        val parsed = assertIs<SessionIntentParseResult.Supported>(result).intent

        assertEquals(setOf(SessionFeature.VIDEO), parsed.features)
        assertEquals(Fixtures.LEGACY_VIDEO, SessionProtocolNegotiation.encodeIntent(parsed))
    }

    @Test
    fun unknownOptionalFeaturesAreIgnoredWithoutBeingEnabled() {
        val result = SessionProtocolNegotiation.negotiate(
            Fixtures.VERSIONED_VIDEO_WITH_AUDIO,
            Fixtures.VERSIONED_VIDEO_WITH_UNKNOWN_FEATURE,
        )
        val agreed = assertIs<SessionNegotiationResult.Agreed>(result)

        assertEquals(setOf(SessionFeature.VIDEO), agreed.features)
        assertEquals(setOf("future_codec"), agreed.ignoredFeatures)
    }

    @Test
    fun unsupportedVersionProducesBoundedUpdateResponse() {
        val result = SessionProtocolNegotiation.parseIntent(Fixtures.UNSUPPORTED_VERSION)
        val rejected = assertIs<SessionIntentParseResult.Rejected>(result)
        assertEquals("unsupported_version", rejected.error.code)
        assertEquals(listOf(SessionProtocol.CURRENT_VERSION), rejected.error.supportedVersions)
        assertEquals(99, rejected.error.receivedVersion)

        val response = Json.decodeFromString<SessionIntentResponseWire>(
            SessionProtocolNegotiation.encodeResponse(SessionNegotiationResult.Rejected(rejected.error)),
        )
        assertEquals("unsupported_version", response.error?.code)
        assertEquals(listOf(SessionProtocol.CURRENT_VERSION), response.error?.supportedVersions)
        assertEquals(99, response.error?.receivedVersion)
    }

    @Test
    fun differentModesFailExplicitlyInsteadOfWaitingForMedia() {
        val result = SessionProtocolNegotiation.negotiate(Fixtures.LEGACY_CONTROL_ONLY, Fixtures.LEGACY_VIDEO)
        val rejected = assertIs<SessionNegotiationResult.Rejected>(result)

        assertEquals("no_common_feature", rejected.error.code)
    }

    @Test
    fun oversizedAndInvalidFeaturePayloadsAreRejectedBeforeNegotiation() {
        val oversized = "{" + "\"video\":false,\"padding\":\"" + "x".repeat(SessionProtocol.MAX_INTENT_BYTES) + "\"}"
        val oversizedResult = assertIs<SessionIntentParseResult.Rejected>(
            SessionProtocolNegotiation.parseIntent(oversized),
        )
        assertEquals("payload_too_large", oversizedResult.error.code)

        val tooManyFeatures = """
            {"protocol_version":1,"features":["control_only","f1","f2","f3","f4","f5","f6","f7","f8"]}
        """.trimIndent()
        val tooManyResult = assertIs<SessionIntentParseResult.Rejected>(
            SessionProtocolNegotiation.parseIntent(tooManyFeatures),
        )
        assertEquals("feature_limit_exceeded", tooManyResult.error.code)
    }

    private object Fixtures {
        const val LEGACY_CONTROL_ONLY = """{"video":false}"""
        const val LEGACY_VIDEO = """{"video":true}"""
        const val VERSIONED_VIDEO_WITH_AUDIO = """{"protocol_version":1,"features":["video","audio"],"video":true}"""
        const val VERSIONED_VIDEO_WITH_UNKNOWN_FEATURE = """{"protocol_version":1,"features":["video","future_codec"],"video":true}"""
        const val UNSUPPORTED_VERSION = """{"protocol_version":99,"features":["video"],"video":true}"""
    }
}
