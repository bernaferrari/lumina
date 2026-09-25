package com.lumina.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Whether a build participated in the session without exposing its identity. */
@Serializable
enum class DiagnosticBuildAvailability(val wireName: String) {
    @SerialName("unknown")
    UNKNOWN("unknown"),

    @SerialName("present")
    PRESENT("present"),

    @SerialName("unavailable")
    UNAVAILABLE("unavailable"),
}

/** Compatibility is a result, not a build identifier. */
@Serializable
enum class DiagnosticBuildCompatibility(val wireName: String) {
    @SerialName("unknown")
    UNKNOWN("unknown"),

    @SerialName("compatible")
    COMPATIBLE("compatible"),

    @SerialName("incompatible")
    INCOMPATIBLE("incompatible"),
}

@Serializable
data class DiagnosticBuildInfo(
    val client: DiagnosticBuildAvailability = DiagnosticBuildAvailability.UNKNOWN,
    val host: DiagnosticBuildAvailability = DiagnosticBuildAvailability.UNKNOWN,
    val compatibility: DiagnosticBuildCompatibility = DiagnosticBuildCompatibility.UNKNOWN,
)

/** How the requested video codec relates to the capabilities reported locally. */
@Serializable
enum class DiagnosticCodecStatus(val wireName: String) {
    @SerialName("unknown")
    UNKNOWN("unknown"),

    @SerialName("available")
    AVAILABLE("available"),

    @SerialName("fallback")
    FALLBACK("fallback"),

    @SerialName("unavailable")
    UNAVAILABLE("unavailable"),
}

@Serializable
data class DiagnosticCodecInfo(
    val requested: VideoCodec? = null,
    val selected: VideoCodec? = null,
    val available: List<VideoCodec> = emptyList(),
    val status: DiagnosticCodecStatus = DiagnosticCodecStatus.UNKNOWN,
    /** Platform implementation names are optional and are bounded before export. */
    val encoder: String? = null,
    val decoder: String? = null,
)

@Serializable
enum class DiagnosticCapability(val wireName: String) {
    @SerialName("video")
    VIDEO("video"),

    @SerialName("audio")
    AUDIO("audio"),

    @SerialName("input")
    INPUT("input"),
}

@Serializable
data class DiagnosticCapabilityInfo(
    val requested: DiagnosticCapability? = null,
    val available: Boolean? = null,
    val remedy: DiagnosticRemedy? = null,
)

/** Route and authenticated presence are safe to export; addresses are intentionally absent. */
@Serializable
data class DiagnosticRouteInfo(
    val kind: HostRouteKind = HostRouteKind.UNKNOWN,
    val presence: HostPresenceOutcome = HostPresenceOutcome.UNKNOWN,
)

@Serializable
enum class DiagnosticFrameAgeState(val wireName: String) {
    @SerialName("unknown")
    UNKNOWN("unknown"),

    @SerialName("fresh")
    FRESH("fresh"),

    @SerialName("stale")
    STALE("stale"),
}

@Serializable
data class DiagnosticFrameInfo(val ageMs: Long? = null, val state: DiagnosticFrameAgeState = DiagnosticFrameAgeState.UNKNOWN) {
    init {
        require(ageMs == null || ageMs >= 0) { "frame age must be null or non-negative" }
        require(ageMs != null || state == DiagnosticFrameAgeState.UNKNOWN) {
            "an unknown frame age cannot have an observed state"
        }
    }
}

/** Requested and observed video dimensions, without exposing frame contents. */
@Serializable
data class DiagnosticResolutionInfo(val requested: Resolution? = null, val observed: Resolution? = null) {
    init {
        listOfNotNull(requested, observed).forEach { resolution ->
            require(resolution.width > 0 && resolution.height > 0) {
                "diagnostic resolution must be positive"
            }
        }
    }
}

@Serializable
enum class DiagnosticFailureCode(val wireName: String) {
    @SerialName("none")
    NONE("none"),

    @SerialName("build_mismatch")
    BUILD_MISMATCH("build_mismatch"),

    @SerialName("route_unreachable")
    ROUTE_UNREACHABLE("route_unreachable"),

    @SerialName("route_refused")
    ROUTE_REFUSED("route_refused"),

    @SerialName("route_failure")
    ROUTE_FAILURE("route_failure"),

    @SerialName("identity_untrusted")
    IDENTITY_UNTRUSTED("identity_untrusted"),

    @SerialName("identity_invalid")
    IDENTITY_INVALID("identity_invalid"),

    @SerialName("permission_required")
    PERMISSION_REQUIRED("permission_required"),

    @SerialName("decoder_unsupported")
    DECODER_UNSUPPORTED("decoder_unsupported"),

    @SerialName("decoder_failure")
    DECODER_FAILURE("decoder_failure"),

    @SerialName("timeout")
    TIMEOUT("timeout"),

    @SerialName("host_busy")
    HOST_BUSY("host_busy"),

    @SerialName("input_failure")
    INPUT_FAILURE("input_failure"),

    @SerialName("unsupported_capability")
    UNSUPPORTED_CAPABILITY("unsupported_capability"),

    @SerialName("unknown")
    UNKNOWN("unknown"),
}

@Serializable
enum class DiagnosticRecoveryState(val wireName: String) {
    @SerialName("none")
    NONE("none"),

    @SerialName("retry_available")
    RETRY_AVAILABLE("retry_available"),

    @SerialName("pairing_required")
    PAIRING_REQUIRED("pairing_required"),

    @SerialName("permission_required")
    PERMISSION_REQUIRED("permission_required"),

    @SerialName("reconnect_required")
    RECONNECT_REQUIRED("reconnect_required"),

    @SerialName("remedy_available")
    REMEDY_AVAILABLE("remedy_available"),
}

/** Stable, localizable remedy identifiers. No dynamic failure text is part of a remedy. */
@Serializable
enum class DiagnosticRemedy(val wireName: String) {
    @SerialName("retry")
    RETRY("retry"),

    @SerialName("reconnect")
    RECONNECT("reconnect"),

    @SerialName("repair_pairing")
    REPAIR_PAIRING("repair_pairing"),

    @SerialName("grant_permission")
    GRANT_PERMISSION("grant_permission"),

    @SerialName("choose_supported_codec")
    CHOOSE_SUPPORTED_CODEC("choose_supported_codec"),

    @SerialName("use_supported_platform")
    USE_SUPPORTED_PLATFORM("use_supported_platform"),

    @SerialName("update_app_and_host")
    UPDATE_APP_AND_HOST("update_app_and_host"),
}

@Serializable
data class DiagnosticRecoveryInfo(
    val code: DiagnosticFailureCode = DiagnosticFailureCode.NONE,
    val state: DiagnosticRecoveryState = DiagnosticRecoveryState.NONE,
    val remedies: List<DiagnosticRemedy> = emptyList(),
) {
    init {
        require(remedies.distinct().size == remedies.size) { "diagnostic remedies must be unique" }
    }
}

/**
 * The only shape permitted for a customer-facing diagnostics export.
 *
 * It intentionally has no host/client names, build IDs, addresses, credentials, payloads,
 * clipboard/file content, or exception messages. Keep additions typed and bounded.
 */
@Serializable
data class SessionDiagnosticReport(
    val schemaVersion: Int = 1,
    val build: DiagnosticBuildInfo = DiagnosticBuildInfo(),
    val codec: DiagnosticCodecInfo = DiagnosticCodecInfo(),
    val route: DiagnosticRouteInfo = DiagnosticRouteInfo(),
    val frame: DiagnosticFrameInfo = DiagnosticFrameInfo(),
    val resolution: DiagnosticResolutionInfo = DiagnosticResolutionInfo(),
    val recovery: DiagnosticRecoveryInfo = DiagnosticRecoveryInfo(),
    val capability: DiagnosticCapabilityInfo = DiagnosticCapabilityInfo(),
) {
    init {
        require(schemaVersion == 1) { "unsupported diagnostic report schema" }
    }
}
