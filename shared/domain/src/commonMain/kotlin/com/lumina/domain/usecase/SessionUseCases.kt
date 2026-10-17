package com.lumina.domain.usecase

import com.lumina.domain.connectivity.TransportNegotiation
import com.lumina.domain.model.Capability
import com.lumina.domain.model.Resolution
import com.lumina.domain.model.StreamQualityProfiles
import com.lumina.domain.model.availableIn
import com.lumina.domain.repository.ConfigRepository
import org.koin.core.annotation.Factory

@Factory
class NegotiateCapabilitiesUseCase(private val configRepository: ConfigRepository) {
    suspend operator fun invoke(hostCaps: Capability, clientCaps: Capability): Capability {
        val config = configRepository.getConfig()
        val profile = StreamQualityProfiles.resolve(config.streaming)
        val negotiatedResolution = minResolution(hostCaps.maxResolution, clientCaps.maxResolution)
        val profileResolution = minResolution(negotiatedResolution, profile.resolution)
        val negotiatedBitrate = minOf(hostCaps.targetBitrateKbps, clientCaps.targetBitrateKbps, profile.targetBitrateKbps)
        val lockedFps = config.streaming.targetFps.coerceIn(24, 120)
        val negotiatedFps =
            if (config.streaming.frameRateLock) {
                minOf(hostCaps.maxFps, clientCaps.maxFps, lockedFps)
            } else {
                minOf(hostCaps.maxFps, clientCaps.maxFps, profile.targetFps, lockedFps)
            }
        val negotiatedColor = if (
            profile.colorSpace == com.lumina.domain.model.ColorSpace.DISPLAY_P3 &&
            hostCaps.colorSpace == com.lumina.domain.model.ColorSpace.DISPLAY_P3 &&
            clientCaps.colorSpace == com.lumina.domain.model.ColorSpace.DISPLAY_P3
        ) {
            com.lumina.domain.model.ColorSpace.DISPLAY_P3
        } else {
            com.lumina.domain.model.ColorSpace.SRGB
        }
        return Capability(
            transport =
            TransportNegotiation.pickTransport(
                hostCaps.transport,
                clientCaps.transport,
                config.app.transportPreference.availableIn(config.features.developerMode),
            ) ?: throw NoOverlappingTransportException(
                hostCaps.transport,
                clientCaps.transport,
                config.app.transportPreference.availableIn(config.features.developerMode),
            ),
            videoCodec =
            pickVideoCodec(
                setOf(hostCaps.videoCodec),
                setOf(clientCaps.videoCodec),
                config.streaming.preferredCodec,
            ) ?: throw NoOverlappingCodecException(
                hostCaps.videoCodec,
                clientCaps.videoCodec,
                config.streaming.preferredCodec,
            ),
            audioCodec = if (hostCaps.audioCodec == clientCaps.audioCodec) hostCaps.audioCodec else clientCaps.audioCodec,
            bidirectionalAudio =
            hostCaps.bidirectionalAudio &&
                clientCaps.bidirectionalAudio &&
                config.features.sessionAudio,
            bidirectionalVideo = hostCaps.bidirectionalVideo && clientCaps.bidirectionalVideo,
            fileTransfer = hostCaps.fileTransfer && clientCaps.fileTransfer,
            clipboardFiles = hostCaps.clipboardFiles && clientCaps.clipboardFiles,
            collaboration = hostCaps.collaboration && clientCaps.collaboration && config.features.collaboration,
            recording = hostCaps.recording && clientCaps.recording && config.features.sessionRecording,
            printing = hostCaps.printing && clientCaps.printing && config.features.printing,
            maxFps = negotiatedFps,
            maxResolution = profileResolution,
            targetBitrateKbps = negotiatedBitrate,
            colorSpace = negotiatedColor,
            e2ee = hostCaps.e2ee && clientCaps.e2ee && config.security.e2ee,
        )
    }

    private fun minResolution(a: Resolution, b: Resolution): Resolution = Resolution(minOf(a.width, b.width), minOf(a.height, b.height))

    /**
     * True intersection: the result is ALWAYS in `hostSupported ∩ clientSupported`.
     * `preferred` only wins when it is mutually supported; otherwise the best-ranked
     * mutually-supported codec is chosen. Returns `null` when there is no common codec.
     */
    private fun pickVideoCodec(
        hostSupported: Set<com.lumina.domain.model.VideoCodec>,
        clientSupported: Set<com.lumina.domain.model.VideoCodec>,
        preferred: com.lumina.domain.model.VideoCodec,
    ): com.lumina.domain.model.VideoCodec? {
        val intersection = hostSupported.intersect(clientSupported)
        if (intersection.isEmpty()) return null
        if (preferred in intersection) return preferred
        return intersection.minByOrNull(::codecRank)
    }

    private fun codecRank(codec: com.lumina.domain.model.VideoCodec): Int = when (codec) {
        com.lumina.domain.model.VideoCodec.AV1 -> 0
        com.lumina.domain.model.VideoCodec.VP9 -> 1
        com.lumina.domain.model.VideoCodec.VP8 -> 2
        com.lumina.domain.model.VideoCodec.H265 -> 3
        com.lumina.domain.model.VideoCodec.H264 -> 4
    }
}
