package com.lumina.ui.components.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.lumina.domain.model.ConnectionStatus
import com.lumina.domain.model.ConnectivityPath
import com.lumina.domain.model.DiagnosticCodecStatus
import com.lumina.domain.model.DiagnosticFailureCode
import com.lumina.domain.model.DiagnosticFrameAgeState
import com.lumina.domain.model.DiagnosticRecoveryState
import com.lumina.domain.model.DiagnosticRemedy
import com.lumina.domain.model.HostPresence
import com.lumina.domain.model.HostRouteKind
import com.lumina.domain.model.Resolution
import com.lumina.domain.model.SessionDiagnosticReport
import com.lumina.domain.model.VideoCodec
import com.lumina.engine.sunshine.SunshineDiagnosticReportInput
import com.lumina.engine.sunshine.SunshineSessionDiagnostic
import com.lumina.engine.sunshine.SunshineSessionDiagnosticCode
import com.lumina.engine.sunshine.SunshineStreamPhase
import com.lumina.engine.sunshine.SunshineStreamState
import com.lumina.engine.sunshine.sunshineDiagnosticReport
import com.lumina.ui.components.OmarchyButton
import com.lumina.ui.components.OmarchyTextButton
import com.lumina.ui.res.Res
import com.lumina.ui.res.session_audio
import com.lumina.ui.res.session_audio_device_failures
import com.lumina.ui.res.session_audio_jitter_drops
import com.lumina.ui.res.session_audio_malformed_packets
import com.lumina.ui.res.session_audio_playback_drops
import com.lumina.ui.res.session_audio_recovery
import com.lumina.ui.res.session_audio_transport_drops
import com.lumina.ui.res.session_diagnostic_codec_available
import com.lumina.ui.res.session_diagnostic_codec_fallback
import com.lumina.ui.res.session_diagnostic_codec_unavailable
import com.lumina.ui.res.session_diagnostic_frame_age
import com.lumina.ui.res.session_diagnostic_frame_fresh
import com.lumina.ui.res.session_diagnostic_frame_stale
import com.lumina.ui.res.session_diagnostic_frame_unknown
import com.lumina.ui.res.session_diagnostic_implementation_unknown
import com.lumina.ui.res.session_diagnostic_label_codec
import com.lumina.ui.res.session_diagnostic_label_decoder
import com.lumina.ui.res.session_diagnostic_label_encoder
import com.lumina.ui.res.session_diagnostic_label_frame_age
import com.lumina.ui.res.session_diagnostic_label_recovery
import com.lumina.ui.res.session_diagnostic_label_remedy
import com.lumina.ui.res.session_diagnostic_label_resolution
import com.lumina.ui.res.session_diagnostic_label_route
import com.lumina.ui.res.session_diagnostic_reconnect
import com.lumina.ui.res.session_diagnostic_recovery_none
import com.lumina.ui.res.session_diagnostic_recovery_pairing
import com.lumina.ui.res.session_diagnostic_recovery_permission
import com.lumina.ui.res.session_diagnostic_recovery_reconnect
import com.lumina.ui.res.session_diagnostic_recovery_remedy
import com.lumina.ui.res.session_diagnostic_recovery_retry
import com.lumina.ui.res.session_diagnostic_remedy_choose_codec
import com.lumina.ui.res.session_diagnostic_remedy_grant_permission
import com.lumina.ui.res.session_diagnostic_remedy_pairing
import com.lumina.ui.res.session_diagnostic_remedy_reconnect
import com.lumina.ui.res.session_diagnostic_remedy_retry
import com.lumina.ui.res.session_diagnostic_remedy_supported_platform
import com.lumina.ui.res.session_diagnostic_remedy_update
import com.lumina.ui.res.session_diagnostic_resolution
import com.lumina.ui.res.session_diagnostic_resolution_unknown
import com.lumina.ui.res.session_diagnostic_retry
import com.lumina.ui.res.session_diagnostic_route_lan
import com.lumina.ui.res.session_diagnostic_route_manual
import com.lumina.ui.res.session_diagnostic_route_relay
import com.lumina.ui.res.session_diagnostic_route_tailnet
import com.lumina.ui.res.session_diagnostic_route_unknown
import com.lumina.ui.res.session_diagnostic_route_wireguard
import com.lumina.ui.res.session_diagnostic_title
import com.lumina.ui.res.session_playback_available
import com.lumina.ui.res.session_recovered_parity_packets
import com.lumina.ui.text.fill
import com.lumina.ui.viewmodel.SessionConnectionState
import com.lumina.ui.viewmodel.SessionPerformanceState
import com.lumina.ui.viewmodel.SessionVideoState
import org.jetbrains.compose.resources.stringResource

/**
 * Builds the customer-safe report from already typed session state. It never
 * consumes endpoint text, exception text, credentials, or stream payloads.
 */
internal fun sessionDiagnosticReportFor(
    connection: SessionConnectionState,
    performance: SessionPerformanceState,
    video: SessionVideoState,
    sunshine: SunshineStreamState,
): SessionDiagnosticReport {
    val route = connection.connectionPath.toHostRouteKind()
    val observedFrameAge = performance.metrics.frameAgeMs.takeIf { it.isFinite() && it > 0.0 }
    sunshine.diagnosticReport?.let { report ->
        return report.copy(
            route = report.route.copy(kind = route),
            frame = if (observedFrameAge == null) {
                report.frame
            } else {
                sunshineDiagnosticReport(
                    SunshineDiagnosticReportInput(frameAgeMs = observedFrameAge),
                ).frame
            },
            resolution = report.resolution.copy(
                observed = report.resolution.observed ?: sunshineObservedResolution(sunshine),
            ),
        )
    }
    val codec = video.sunshineSelectedCodec?.wireName()
    val typedFailure = sunshine.diagnostic ?: when {
        video.sunshineErrorMessage != null && video.sunshineServerInfo == null ->
            SunshineSessionDiagnostic(SunshineSessionDiagnosticCode.ROUTE_UNREACHABLE)
        video.sunshineErrorMessage != null && !video.sunshineIdentityAvailable ->
            SunshineSessionDiagnostic(SunshineSessionDiagnosticCode.IDENTITY_UNTRUSTED)
        video.sunshineErrorMessage != null && video.sunshineSelectedCodec == null ->
            SunshineSessionDiagnostic(SunshineSessionDiagnosticCode.DECODER_UNSUPPORTED)
        video.sunshineErrorMessage != null ||
            sunshine.phase == SunshineStreamPhase.FAILED ||
            connection.connectionStatus == ConnectionStatus.ERROR ->
            SunshineSessionDiagnostic(SunshineSessionDiagnosticCode.UNKNOWN)
        else -> null
    }
    return sunshineDiagnosticReport(
        SunshineDiagnosticReportInput(
            requestedCodec = codec,
            selectedCodec = codec,
            availableCodecs = codec?.let(::setOf) ?: emptySet(),
            codecAvailabilityKnown = codec != null,
            presence = HostPresence.unknown(routeKind = route),
            frameAgeMs = observedFrameAge,
            observedWidth = sunshineObservedResolution(sunshine)?.width,
            observedHeight = sunshineObservedResolution(sunshine)?.height,
            diagnostic = typedFailure,
        ),
    )
}

private fun sunshineObservedResolution(sunshine: SunshineStreamState): Resolution? =
    if (sunshine.phase == SunshineStreamPhase.STREAMING && sunshine.width > 0 && sunshine.height > 0) {
        Resolution(sunshine.width, sunshine.height)
    } else {
        null
    }

internal fun SessionDiagnosticReport.isActionable(): Boolean = recovery.code != DiagnosticFailureCode.NONE ||
    recovery.remedies.isNotEmpty() ||
    frame.state == DiagnosticFrameAgeState.STALE ||
    codec.status == DiagnosticCodecStatus.FALLBACK ||
    codec.status == DiagnosticCodecStatus.UNAVAILABLE

@Composable
internal fun SessionDiagnosticsPanel(
    report: SessionDiagnosticReport,
    advanced: Boolean,
    onRetry: (() -> Unit)? = null,
    onReconnect: (() -> Unit)? = null,
    audioHealth: com.lumina.engine.sunshine.SunshineAudioHealth? = null,
    modifier: Modifier = Modifier,
) {
    val l10nAudio = stringResource(Res.string.session_audio)
    val l10nPlaybackAvailable = stringResource(Res.string.session_playback_available)
    val l10nAudioTransportDrops = stringResource(Res.string.session_audio_transport_drops)
    val l10nAudioRecovery = stringResource(Res.string.session_audio_recovery)
    val l10nRecoveredParityPackets = stringResource(Res.string.session_recovered_parity_packets)
    val l10nAudioMalformedPackets = stringResource(Res.string.session_audio_malformed_packets)
    val l10nAudioJitterDrops = stringResource(Res.string.session_audio_jitter_drops)
    val l10nAudioPlaybackDrops = stringResource(Res.string.session_audio_playback_drops)
    val l10nAudioDeviceFailures = stringResource(Res.string.session_audio_device_failures)
    if (!advanced && !report.isActionable()) return
    val remedy = report.recovery.remedies.firstOrNull()
    val hasFailure = report.recovery.code != DiagnosticFailureCode.NONE
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
        shape = RoundedCornerShape(3.dp),
        color = if (hasFailure) {
            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.88f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerHigh
        },
        contentColor = if (hasFailure) {
            MaterialTheme.colorScheme.onErrorContainer
        } else {
            MaterialTheme.colorScheme.onSurface
        },
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(stringResource(Res.string.session_diagnostic_title), style = MaterialTheme.typography.titleSmall)
            audioHealth?.takeIf { advanced && it.available }?.let { audio ->
                DiagnosticRow(l10nAudio, audio.error ?: l10nPlaybackAvailable)
                DiagnosticRow(l10nAudioTransportDrops, audio.transportDrops.toString())
                DiagnosticRow(l10nAudioRecovery, l10nRecoveredParityPackets.fill(audio.recoveredPackets, audio.fecPackets))
                DiagnosticRow(l10nAudioMalformedPackets, audio.malformedPackets.toString())
                DiagnosticRow(l10nAudioJitterDrops, audio.jitterDrops.toString())
                DiagnosticRow(l10nAudioPlaybackDrops, audio.playbackDrops.toString())
                DiagnosticRow(l10nAudioDeviceFailures, audio.sinkFailures.toString())
            }
            DiagnosticRow(
                stringResource(Res.string.session_diagnostic_label_route),
                diagnosticRouteLabel(report.route.kind),
            )
            DiagnosticRow(
                stringResource(Res.string.session_diagnostic_label_codec),
                diagnosticCodecLabel(report),
            )
            DiagnosticRow(
                stringResource(Res.string.session_diagnostic_label_decoder),
                diagnosticImplementationLabel(report.codec.decoder),
            )
            DiagnosticRow(
                stringResource(Res.string.session_diagnostic_label_encoder),
                diagnosticImplementationLabel(report.codec.encoder),
            )
            DiagnosticRow(
                stringResource(Res.string.session_diagnostic_label_resolution),
                diagnosticResolutionLabel(report),
            )
            DiagnosticRow(
                stringResource(Res.string.session_diagnostic_label_frame_age),
                diagnosticFrameLabel(report),
            )
            DiagnosticRow(
                stringResource(Res.string.session_diagnostic_label_recovery),
                diagnosticRecoveryLabel(report.recovery.state),
            )
            DiagnosticRow(
                stringResource(Res.string.session_diagnostic_label_remedy),
                diagnosticRemedyLabel(remedy),
            )
            when (remedy) {
                DiagnosticRemedy.RETRY -> onRetry?.let {
                    OmarchyButton(onClick = it, modifier = Modifier.heightIn(min = 44.dp)) {
                        Text(stringResource(Res.string.session_diagnostic_retry))
                    }
                }
                DiagnosticRemedy.RECONNECT -> onReconnect?.let {
                    OmarchyTextButton(onClick = it, modifier = Modifier.heightIn(min = 44.dp)) {
                        Text(stringResource(Res.string.session_diagnostic_reconnect))
                    }
                }
                else -> Unit
            }
        }
    }
}

@Composable
private fun DiagnosticRow(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(0.38f))
        Text(value, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(0.62f))
    }
}

@Composable
private fun diagnosticRouteLabel(kind: HostRouteKind): String = when (kind) {
    HostRouteKind.LAN -> stringResource(Res.string.session_diagnostic_route_lan)
    HostRouteKind.TAILNET_DIRECT,
    HostRouteKind.TAILNET_RELAYED,
    HostRouteKind.TAILNET_UNKNOWN,
    -> stringResource(Res.string.session_diagnostic_route_tailnet)
    HostRouteKind.PRODUCT_RELAY -> stringResource(Res.string.session_diagnostic_route_relay)
    HostRouteKind.MANUAL -> stringResource(Res.string.session_diagnostic_route_manual)
    HostRouteKind.WIREGUARD -> stringResource(Res.string.session_diagnostic_route_wireguard)
    HostRouteKind.UNKNOWN -> stringResource(Res.string.session_diagnostic_route_unknown)
}

@Composable
private fun diagnosticCodecLabel(report: SessionDiagnosticReport): String = when (report.codec.status) {
    DiagnosticCodecStatus.AVAILABLE -> stringResource(
        Res.string.session_diagnostic_codec_available,
        report.codec.selected?.diagnosticLabel() ?: stringResource(Res.string.session_diagnostic_route_unknown),
    )
    DiagnosticCodecStatus.FALLBACK -> stringResource(
        Res.string.session_diagnostic_codec_fallback,
        report.codec.selected?.diagnosticLabel() ?: stringResource(Res.string.session_diagnostic_route_unknown),
    )
    DiagnosticCodecStatus.UNAVAILABLE -> stringResource(Res.string.session_diagnostic_codec_unavailable)
    DiagnosticCodecStatus.UNKNOWN -> stringResource(Res.string.session_diagnostic_route_unknown)
}

@Composable
private fun diagnosticFrameLabel(report: SessionDiagnosticReport): String = when (report.frame.state) {
    DiagnosticFrameAgeState.FRESH -> stringResource(
        Res.string.session_diagnostic_frame_age,
        report.frame.ageMs?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0,
    ) + " · " + stringResource(Res.string.session_diagnostic_frame_fresh)
    DiagnosticFrameAgeState.STALE -> stringResource(
        Res.string.session_diagnostic_frame_age,
        report.frame.ageMs?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0,
    ) + " · " + stringResource(Res.string.session_diagnostic_frame_stale)
    DiagnosticFrameAgeState.UNKNOWN -> stringResource(Res.string.session_diagnostic_frame_unknown)
}

@Composable
private fun diagnosticResolutionLabel(report: SessionDiagnosticReport): String {
    val resolution = report.resolution.observed ?: report.resolution.requested
        ?: return stringResource(Res.string.session_diagnostic_resolution_unknown)
    return stringResource(
        Res.string.session_diagnostic_resolution,
        resolution.width,
        resolution.height,
    )
}

@Composable
private fun diagnosticImplementationLabel(name: String?): String =
    name ?: stringResource(Res.string.session_diagnostic_implementation_unknown)

@Composable
private fun diagnosticRecoveryLabel(state: DiagnosticRecoveryState): String = when (state) {
    DiagnosticRecoveryState.NONE -> stringResource(Res.string.session_diagnostic_recovery_none)
    DiagnosticRecoveryState.RETRY_AVAILABLE -> stringResource(Res.string.session_diagnostic_recovery_retry)
    DiagnosticRecoveryState.RECONNECT_REQUIRED -> stringResource(Res.string.session_diagnostic_recovery_reconnect)
    DiagnosticRecoveryState.PAIRING_REQUIRED -> stringResource(Res.string.session_diagnostic_recovery_pairing)
    DiagnosticRecoveryState.PERMISSION_REQUIRED -> stringResource(Res.string.session_diagnostic_recovery_permission)
    DiagnosticRecoveryState.REMEDY_AVAILABLE -> stringResource(Res.string.session_diagnostic_recovery_remedy)
}

@Composable
private fun diagnosticRemedyLabel(remedy: DiagnosticRemedy?): String = when (remedy) {
    null -> stringResource(Res.string.session_diagnostic_recovery_none)
    DiagnosticRemedy.RETRY -> stringResource(Res.string.session_diagnostic_remedy_retry)
    DiagnosticRemedy.RECONNECT -> stringResource(Res.string.session_diagnostic_remedy_reconnect)
    DiagnosticRemedy.REPAIR_PAIRING -> stringResource(Res.string.session_diagnostic_remedy_pairing)
    DiagnosticRemedy.GRANT_PERMISSION -> stringResource(Res.string.session_diagnostic_remedy_grant_permission)
    DiagnosticRemedy.CHOOSE_SUPPORTED_CODEC -> stringResource(Res.string.session_diagnostic_remedy_choose_codec)
    DiagnosticRemedy.USE_SUPPORTED_PLATFORM -> stringResource(Res.string.session_diagnostic_remedy_supported_platform)
    DiagnosticRemedy.UPDATE_APP_AND_HOST -> stringResource(Res.string.session_diagnostic_remedy_update)
}

private fun ConnectivityPath?.toHostRouteKind(): HostRouteKind = when (this) {
    ConnectivityPath.MDNS,
    ConnectivityPath.DIRECT_P2P,
    -> HostRouteKind.LAN
    ConnectivityPath.TAILSCALE -> HostRouteKind.TAILNET_UNKNOWN
    ConnectivityPath.RELAY -> HostRouteKind.PRODUCT_RELAY
    ConnectivityPath.WIREGUARD -> HostRouteKind.WIREGUARD
    ConnectivityPath.MANUAL -> HostRouteKind.MANUAL
    ConnectivityPath.PRECONNECT,
    null,
    -> HostRouteKind.UNKNOWN
}

private fun VideoCodec.wireName(): String = when (this) {
    VideoCodec.AV1 -> "av1"
    VideoCodec.VP9 -> "vp9"
    VideoCodec.VP8 -> "vp8"
    VideoCodec.H265 -> "hevc"
    VideoCodec.H264 -> "h264"
}

private fun VideoCodec.diagnosticLabel(): String = when (this) {
    VideoCodec.AV1 -> "AV1"
    VideoCodec.VP9 -> "VP9"
    VideoCodec.VP8 -> "VP8"
    VideoCodec.H265 -> "HEVC"
    VideoCodec.H264 -> "H.264"
}
