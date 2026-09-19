package com.luminaflex.engine.sunshine

import com.luminaflex.domain.model.DiagnosticBuildCompatibility
import com.luminaflex.domain.model.DiagnosticCapability
import com.luminaflex.domain.model.DiagnosticCapabilityInfo
import com.luminaflex.domain.model.DiagnosticCodecInfo
import com.luminaflex.domain.model.DiagnosticCodecStatus
import com.luminaflex.domain.model.DiagnosticFailureCode
import com.luminaflex.domain.model.DiagnosticFrameAgeState
import com.luminaflex.domain.model.DiagnosticFrameInfo
import com.luminaflex.domain.model.DiagnosticRecoveryInfo
import com.luminaflex.domain.model.DiagnosticRecoveryState
import com.luminaflex.domain.model.DiagnosticRemedy
import com.luminaflex.domain.model.DiagnosticResolutionInfo
import com.luminaflex.domain.model.DiagnosticRouteInfo
import com.luminaflex.domain.model.HostPresence
import com.luminaflex.domain.model.SessionDiagnosticReport
import com.luminaflex.domain.model.Resolution
import com.luminaflex.domain.model.VideoCodec
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.math.roundToLong

/** Inputs to the safe report adapter; no identity, endpoint, or content fields are accepted. */
data class SunshineDiagnosticReportInput(
    val clientBuild: com.luminaflex.domain.model.DiagnosticBuildAvailability =
        com.luminaflex.domain.model.DiagnosticBuildAvailability.UNKNOWN,
    val hostBuild: com.luminaflex.domain.model.DiagnosticBuildAvailability =
        com.luminaflex.domain.model.DiagnosticBuildAvailability.UNKNOWN,
    val buildCompatibility: DiagnosticBuildCompatibility = DiagnosticBuildCompatibility.UNKNOWN,
    val requestedCodec: String? = null,
    val selectedCodec: String? = null,
    val availableCodecs: Set<String> = emptySet(),
    val codecAvailabilityKnown: Boolean = true,
    val presence: HostPresence = HostPresence.unknown(),
    val frameAgeMs: Double? = null,
    val requestedWidth: Int? = null,
    val requestedHeight: Int? = null,
    val observedWidth: Int? = null,
    val observedHeight: Int? = null,
    val encoderName: String? = null,
    val decoderName: String? = null,
    val diagnostic: SunshineSessionDiagnostic? = null,
    val failure: Throwable? = null,
    val requestedCapability: SunshinePlaybackCapability? = null,
    val availableCapabilities: Set<SunshinePlaybackCapability> = emptySet(),
)

/** Build a deterministic report whose fields are all safe to show or export. */
fun sunshineDiagnosticReport(input: SunshineDiagnosticReportInput): SessionDiagnosticReport {
    val requested = input.requestedCodec.toVideoCodec()
    val selected = input.selectedCodec.toVideoCodec()
    val available = input.availableCodecs
        .mapNotNull(String::toVideoCodec)
        .distinct()
        .sortedBy(VideoCodec::ordinal)
    val codecStatus = when {
        !input.codecAvailabilityKnown -> DiagnosticCodecStatus.UNKNOWN
        requested == null -> DiagnosticCodecStatus.UNKNOWN
        selected != null && selected != requested -> DiagnosticCodecStatus.FALLBACK
        selected != null && selected in available -> DiagnosticCodecStatus.AVAILABLE
        requested in available -> DiagnosticCodecStatus.AVAILABLE
        else -> DiagnosticCodecStatus.UNAVAILABLE
    }

    val capability = input.requestedCapability?.let { requestedCapability ->
        val safeCapability = requestedCapability.toDiagnosticCapability()
        val availableOnPlatform = requestedCapability in input.availableCapabilities
        DiagnosticCapabilityInfo(
            requested = safeCapability,
            available = availableOnPlatform,
            remedy = if (availableOnPlatform) null else DiagnosticRemedy.USE_SUPPORTED_PLATFORM,
        )
    } ?: DiagnosticCapabilityInfo()

    val classified = input.diagnostic ?: input.failure?.let(::sunshineSessionDiagnostic)
    val code = when {
        input.buildCompatibility == DiagnosticBuildCompatibility.INCOMPATIBLE ->
            DiagnosticFailureCode.BUILD_MISMATCH
        capability.available == false -> DiagnosticFailureCode.UNSUPPORTED_CAPABILITY
        codecStatus == DiagnosticCodecStatus.UNAVAILABLE -> DiagnosticFailureCode.DECODER_UNSUPPORTED
        classified != null -> classified.code.toReportCode()
        else -> DiagnosticFailureCode.NONE
    }

    val remedies = remediesFor(code)
    val state = when {
        code == DiagnosticFailureCode.BUILD_MISMATCH -> DiagnosticRecoveryState.REMEDY_AVAILABLE
        code == DiagnosticFailureCode.UNSUPPORTED_CAPABILITY -> DiagnosticRecoveryState.REMEDY_AVAILABLE
        classified != null -> classified.recoveryState.toReportState()
        remedies.isEmpty() -> DiagnosticRecoveryState.NONE
        else -> DiagnosticRecoveryState.RETRY_AVAILABLE
    }

    return SessionDiagnosticReport(
        build = com.luminaflex.domain.model.DiagnosticBuildInfo(
            client = input.clientBuild,
            host = input.hostBuild,
            compatibility = input.buildCompatibility,
        ),
        codec = DiagnosticCodecInfo(
            requested = requested,
            selected = selected,
            available = available,
            status = codecStatus,
            encoder = input.encoderName.toSafeImplementationName(),
            decoder = input.decoderName.toSafeImplementationName(),
        ),
        route = DiagnosticRouteInfo(
            kind = input.presence.routeKind,
            presence = input.presence.outcome,
        ),
        frame = input.frameAgeMs.toFrameInfo(),
        resolution = DiagnosticResolutionInfo(
            requested = input.requestedResolution(),
            observed = input.observedResolution(),
        ),
        recovery = DiagnosticRecoveryInfo(
            code = code,
            state = state,
            remedies = remedies,
        ),
        capability = capability,
    )
}

private fun SunshineDiagnosticReportInput.requestedResolution(): Resolution? =
    safeResolution(requestedWidth, requestedHeight)

private fun SunshineDiagnosticReportInput.observedResolution(): Resolution? =
    safeResolution(observedWidth, observedHeight)

private fun safeResolution(width: Int?, height: Int?): Resolution? =
    if (width != null && height != null && width in 1..8_192 && height in 1..8_192) {
        Resolution(width, height)
    } else {
        null
    }

private fun String?.toSafeImplementationName(): String? = this
    ?.takeIf { it.length in 1..128 && it.all { character -> character.isLetterOrDigit() || character in ".-_" } }

/** Serialize only the safe typed report; exception and transport payloads are never consulted here. */
fun SessionDiagnosticReport.toSafeDiagnosticJson(): String = SAFE_JSON.encodeToString(this)

private val SAFE_JSON = Json {
    encodeDefaults = true
    explicitNulls = false
}

private fun String?.toVideoCodec(): VideoCodec? = when (this?.trim()?.lowercase()) {
    "av1" -> VideoCodec.AV1
    "vp9" -> VideoCodec.VP9
    "vp8" -> VideoCodec.VP8
    "h265", "hevc" -> VideoCodec.H265
    "h264" -> VideoCodec.H264
    else -> null
}

private fun SunshinePlaybackCapability.toDiagnosticCapability(): DiagnosticCapability = when (this) {
    SunshinePlaybackCapability.VIDEO -> DiagnosticCapability.VIDEO
    SunshinePlaybackCapability.AUDIO -> DiagnosticCapability.AUDIO
}

private fun SunshineSessionDiagnosticCode.toReportCode(): DiagnosticFailureCode = when (this) {
    SunshineSessionDiagnosticCode.ROUTE_UNREACHABLE -> DiagnosticFailureCode.ROUTE_UNREACHABLE
    SunshineSessionDiagnosticCode.ROUTE_REFUSED -> DiagnosticFailureCode.ROUTE_REFUSED
    SunshineSessionDiagnosticCode.ROUTE_FAILURE -> DiagnosticFailureCode.ROUTE_FAILURE
    SunshineSessionDiagnosticCode.IDENTITY_UNTRUSTED -> DiagnosticFailureCode.IDENTITY_UNTRUSTED
    SunshineSessionDiagnosticCode.IDENTITY_INVALID -> DiagnosticFailureCode.IDENTITY_INVALID
    SunshineSessionDiagnosticCode.PERMISSION_REQUIRED -> DiagnosticFailureCode.PERMISSION_REQUIRED
    SunshineSessionDiagnosticCode.DECODER_UNSUPPORTED -> DiagnosticFailureCode.DECODER_UNSUPPORTED
    SunshineSessionDiagnosticCode.DECODER_FAILURE -> DiagnosticFailureCode.DECODER_FAILURE
    SunshineSessionDiagnosticCode.TIMEOUT -> DiagnosticFailureCode.TIMEOUT
    SunshineSessionDiagnosticCode.HOST_BUSY -> DiagnosticFailureCode.HOST_BUSY
    SunshineSessionDiagnosticCode.INPUT_FAILURE -> DiagnosticFailureCode.INPUT_FAILURE
    SunshineSessionDiagnosticCode.UNSUPPORTED_CAPABILITY -> DiagnosticFailureCode.UNSUPPORTED_CAPABILITY
    SunshineSessionDiagnosticCode.UNKNOWN -> DiagnosticFailureCode.UNKNOWN
}

private fun SunshineSessionRecoveryState?.toReportState(): DiagnosticRecoveryState = when (this) {
    SunshineSessionRecoveryState.RETRY_AVAILABLE -> DiagnosticRecoveryState.RETRY_AVAILABLE
    SunshineSessionRecoveryState.PAIRING_REQUIRED -> DiagnosticRecoveryState.PAIRING_REQUIRED
    SunshineSessionRecoveryState.PERMISSION_REQUIRED -> DiagnosticRecoveryState.PERMISSION_REQUIRED
    SunshineSessionRecoveryState.RECONNECT_REQUIRED -> DiagnosticRecoveryState.RECONNECT_REQUIRED
    SunshineSessionRecoveryState.NONE, null -> DiagnosticRecoveryState.NONE
}

private fun remediesFor(code: DiagnosticFailureCode): List<DiagnosticRemedy> = when (code) {
    DiagnosticFailureCode.BUILD_MISMATCH -> listOf(DiagnosticRemedy.UPDATE_APP_AND_HOST)
    DiagnosticFailureCode.ROUTE_UNREACHABLE,
    DiagnosticFailureCode.ROUTE_REFUSED,
    DiagnosticFailureCode.ROUTE_FAILURE,
    DiagnosticFailureCode.HOST_BUSY,
    DiagnosticFailureCode.INPUT_FAILURE,
    -> listOf(DiagnosticRemedy.RECONNECT)
    DiagnosticFailureCode.IDENTITY_UNTRUSTED,
    DiagnosticFailureCode.IDENTITY_INVALID,
    -> listOf(DiagnosticRemedy.REPAIR_PAIRING)
    DiagnosticFailureCode.PERMISSION_REQUIRED -> listOf(DiagnosticRemedy.GRANT_PERMISSION)
    DiagnosticFailureCode.DECODER_UNSUPPORTED -> listOf(DiagnosticRemedy.CHOOSE_SUPPORTED_CODEC)
    DiagnosticFailureCode.DECODER_FAILURE,
    DiagnosticFailureCode.TIMEOUT,
    DiagnosticFailureCode.UNKNOWN,
    -> listOf(DiagnosticRemedy.RETRY)
    DiagnosticFailureCode.UNSUPPORTED_CAPABILITY -> listOf(DiagnosticRemedy.USE_SUPPORTED_PLATFORM)
    DiagnosticFailureCode.NONE -> emptyList()
}

private fun Double?.toFrameInfo(): DiagnosticFrameInfo {
    if (this == null || !isFinite() || this < 0.0) return DiagnosticFrameInfo()
    val ageMs = roundToLong()
    return DiagnosticFrameInfo(
        ageMs = ageMs,
        state = if (ageMs > STALE_FRAME_AGE_MS) DiagnosticFrameAgeState.STALE else DiagnosticFrameAgeState.FRESH,
    )
}

private const val STALE_FRAME_AGE_MS = 1_000L
