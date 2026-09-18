package com.luminaflex.engine.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Versioned boundary for the control/media intent exchanged before a session
 * subscribes to video.
 *
 * The current Rust transport still understands the original `{ "video": ... }`
 * shape. A missing [SessionIntentWire.protocolVersion] therefore means version
 * 1, and [SessionProtocolNegotiation.parseIntent] maps that legacy shape into
 * the same typed model used by newer peers.
 */
object SessionProtocol {
    const val CURRENT_VERSION: Int = 1
    const val MAX_INTENT_BYTES: Int = 8 * 1024
    const val MAX_FEATURES: Int = 8
    const val MAX_FEATURE_NAME_LENGTH: Int = 32

    val supportedVersions: List<Int> = listOf(CURRENT_VERSION)
}

/** Features that have an explicitly defined meaning in the session intent. */
enum class SessionFeature(val wireName: String) {
    /** A control session that does not subscribe to a video stream. */
    CONTROL_ONLY("control_only"),

    /** A session that asks the host to create a video stream. */
    VIDEO("video"),

    /** Optional remote audio, negotiated independently from video. */
    AUDIO("audio"),
    ;

    companion object {
        private val byWireName = entries.associateBy(SessionFeature::wireName)

        fun fromWireName(value: String): SessionFeature? = byWireName[value]
    }
}

/** Stable wire representation of a session intent. */
@Serializable
data class SessionIntentWire(
    @SerialName("protocol_version") val protocolVersion: Int? = null,
    val features: List<String> = emptyList(),
    /** Version-1 compatibility field used by old viewers and hosts. */
    val video: Boolean? = null,
)

/** Stable machine-readable error returned when intent negotiation is rejected. */
@Serializable
data class SessionNegotiationErrorWire(
    val code: String,
    val message: String,
    @SerialName("supported_versions") val supportedVersions: List<Int> = emptyList(),
    @SerialName("received_version") val receivedVersion: Int? = null,
)

/** Versioned response envelope; old peers continue to use the `video` field. */
@Serializable
data class SessionIntentResponseWire(
    @SerialName("protocol_version") val protocolVersion: Int? = null,
    val features: List<String> = emptyList(),
    val video: Boolean? = null,
    val error: SessionNegotiationErrorWire? = null,
)

/** Parsed, bounded intent with unknown optional features kept for diagnostics only. */
data class SessionIntent(
    val protocolVersion: Int,
    val features: Set<SessionFeature>,
    val unknownFeatures: Set<String> = emptySet(),
    val legacyWire: Boolean = false,
) {
    val requestsVideo: Boolean get() = SessionFeature.VIDEO in features

    companion object {
        fun legacy(video: Boolean): SessionIntent = SessionIntent(
            protocolVersion = SessionProtocol.CURRENT_VERSION,
            features = setOf(if (video) SessionFeature.VIDEO else SessionFeature.CONTROL_ONLY),
            legacyWire = true,
        )
    }
}

sealed interface SessionIntentParseResult {
    data class Supported(val intent: SessionIntent) : SessionIntentParseResult

    data class Rejected(val error: SessionNegotiationError) : SessionIntentParseResult
}

data class SessionNegotiationError(
    val code: String,
    val message: String,
    val supportedVersions: List<Int> = emptyList(),
    val receivedVersion: Int? = null,
) {
    fun toWire(): SessionNegotiationErrorWire = SessionNegotiationErrorWire(
        code = code,
        message = message,
        supportedVersions = supportedVersions,
        receivedVersion = receivedVersion,
    )
}

sealed interface SessionNegotiationResult {
    data class Agreed(
        val protocolVersion: Int,
        val features: Set<SessionFeature>,
        /** Unknown optional features are intentionally never copied into [features]. */
        val ignoredFeatures: Set<String> = emptySet(),
    ) : SessionNegotiationResult

    data class Rejected(val error: SessionNegotiationError) : SessionNegotiationResult
}

/**
 * Pure parser/negotiator for the session-intent wire contract.
 *
 * This is deliberately independent of a transport. It gives every engine a
 * bounded decision before it starts a media pump, while retaining a migration
 * path for peers that only know the original `video` boolean.
 */
object SessionProtocolNegotiation {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    fun parseIntent(serialized: String): SessionIntentParseResult {
        if (serialized.encodeToByteArray().size > SessionProtocol.MAX_INTENT_BYTES) {
            return rejected(
                code = "payload_too_large",
                message = "Session intent exceeds the protocol size limit.",
            )
        }

        val wire = runCatching { json.decodeFromString<SessionIntentWire>(serialized) }
            .getOrElse {
                return rejected(
                    code = "malformed_intent",
                    message = "Session intent is not a valid supported payload.",
                )
            }

        val version = wire.protocolVersion ?: SessionProtocol.CURRENT_VERSION
        if (version !in SessionProtocol.supportedVersions) {
            return rejected(
                code = "unsupported_version",
                message = "Update the host and viewer to a compatible protocol version.",
                supportedVersions = SessionProtocol.supportedVersions,
                receivedVersion = version,
            )
        }
        if (wire.features.size > SessionProtocol.MAX_FEATURES) {
            return rejected(
                code = "feature_limit_exceeded",
                message = "Session intent contains too many features.",
            )
        }
        if (wire.features.any { it.isBlank() || it.length > SessionProtocol.MAX_FEATURE_NAME_LENGTH }) {
            return rejected(
                code = "invalid_feature",
                message = "Session intent contains an invalid feature name.",
            )
        }

        val known = wire.features.mapNotNull(SessionFeature::fromWireName).toMutableSet()
        val unknown = wire.features.filter { SessionFeature.fromWireName(it) == null }.toSet()
        val legacyVideo = wire.video
        val hasMode = SessionFeature.CONTROL_ONLY in known || SessionFeature.VIDEO in known

        if (legacyVideo != null) {
            val mode = if (legacyVideo) SessionFeature.VIDEO else SessionFeature.CONTROL_ONLY
            if (hasMode && mode !in known) {
                return rejected(
                    code = "conflicting_intent",
                    message = "Session intent contains conflicting video and feature values.",
                )
            }
            known += mode
        }

        val hasControlOnly = SessionFeature.CONTROL_ONLY in known
        val hasVideo = SessionFeature.VIDEO in known
        if (hasControlOnly == hasVideo) {
            return rejected(
                code = "invalid_intent",
                message = "Session intent must select exactly one control or video mode.",
            )
        }

        return SessionIntentParseResult.Supported(
            SessionIntent(
                protocolVersion = version,
                features = known,
                unknownFeatures = unknown,
                legacyWire = wire.protocolVersion == null && wire.features.isEmpty() && legacyVideo != null,
            ),
        )
    }

    fun negotiate(local: SessionIntent, peer: SessionIntent): SessionNegotiationResult {
        val localVersion = validateVersion(local.protocolVersion) ?: return SessionNegotiationResult.Rejected(
            unsupportedVersion(local.protocolVersion),
        )
        val peerVersion = validateVersion(peer.protocolVersion) ?: return SessionNegotiationResult.Rejected(
            unsupportedVersion(peer.protocolVersion),
        )
        val common = local.features.intersect(peer.features)
        if (SessionFeature.CONTROL_ONLY !in common && SessionFeature.VIDEO !in common) {
            return SessionNegotiationResult.Rejected(
                SessionNegotiationError(
                    code = "no_common_feature",
                    message = "The host and viewer have no common session mode.",
                ),
            )
        }

        return SessionNegotiationResult.Agreed(
            protocolVersion = minOf(localVersion, peerVersion),
            features = common,
            ignoredFeatures = local.unknownFeatures + peer.unknownFeatures,
        )
    }

    fun negotiate(localSerialized: String, peerSerialized: String): SessionNegotiationResult {
        val local = when (val parsed = parseIntent(localSerialized)) {
            is SessionIntentParseResult.Supported -> parsed.intent
            is SessionIntentParseResult.Rejected -> return SessionNegotiationResult.Rejected(parsed.error)
        }
        val peer = when (val parsed = parseIntent(peerSerialized)) {
            is SessionIntentParseResult.Supported -> parsed.intent
            is SessionIntentParseResult.Rejected -> return SessionNegotiationResult.Rejected(parsed.error)
        }
        return negotiate(local, peer)
    }

    fun encodeIntent(intent: SessionIntent, legacyCompatible: Boolean = intent.legacyWire): String {
        require(validateVersion(intent.protocolVersion) != null) { "Unsupported session protocol version" }
        val wire = if (legacyCompatible) {
            SessionIntentWire(video = intent.requestsVideo)
        } else {
            require(intent.features.size + intent.unknownFeatures.size <= SessionProtocol.MAX_FEATURES) {
                "Too many session features"
            }
            require(intent.features.all { it.wireName.length <= SessionProtocol.MAX_FEATURE_NAME_LENGTH }) {
                "Invalid session feature name"
            }
            SessionIntentWire(
                protocolVersion = intent.protocolVersion,
                features = (intent.features.map(SessionFeature::wireName) + intent.unknownFeatures).distinct().sorted(),
                video = intent.requestsVideo,
            )
        }
        return json.encodeToString(wire)
    }

    fun encodeResponse(result: SessionNegotiationResult): String {
        val wire = when (result) {
            is SessionNegotiationResult.Agreed -> SessionIntentResponseWire(
                protocolVersion = result.protocolVersion,
                features = result.features.map(SessionFeature::wireName).sorted(),
                video = SessionFeature.VIDEO in result.features,
            )
            is SessionNegotiationResult.Rejected -> SessionIntentResponseWire(error = result.error.toWire())
        }
        return json.encodeToString(wire)
    }

    private fun validateVersion(version: Int): Int? = version.takeIf { it in SessionProtocol.supportedVersions }

    private fun unsupportedVersion(version: Int): SessionNegotiationError = SessionNegotiationError(
        code = "unsupported_version",
        message = "Update the host and viewer to a compatible protocol version.",
        supportedVersions = SessionProtocol.supportedVersions,
        receivedVersion = version,
    )

    private fun rejected(
        code: String,
        message: String,
        supportedVersions: List<Int> = emptyList(),
        receivedVersion: Int? = null,
    ): SessionIntentParseResult.Rejected = SessionIntentParseResult.Rejected(
        SessionNegotiationError(
            code = code,
            message = message,
            supportedVersions = supportedVersions,
            receivedVersion = receivedVersion,
        ),
    )
}
