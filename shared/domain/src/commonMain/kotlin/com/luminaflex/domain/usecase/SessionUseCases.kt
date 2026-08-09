package com.luminaflex.domain.usecase

import com.luminaflex.domain.connectivity.TransportNegotiation
import com.luminaflex.domain.model.Capability
import com.luminaflex.domain.model.Resolution
import com.luminaflex.domain.model.StreamQualityProfiles
import com.luminaflex.domain.repository.ConfigRepository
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
        val negotiatedColor =
            when {
                hostCaps.colorSpace == clientCaps.colorSpace -> hostCaps.colorSpace
                hostCaps.colorSpace == profile.colorSpace -> hostCaps.colorSpace
                clientCaps.colorSpace == profile.colorSpace -> clientCaps.colorSpace
                else -> com.luminaflex.domain.model.ColorSpace.SRGB
            }
        return Capability(
            transport =
            TransportNegotiation.pickTransport(
                hostCaps.transport,
                clientCaps.transport,
                config.app.transportPreference,
            ) ?: throw NoOverlappingTransportException(
                hostCaps.transport,
                clientCaps.transport,
                config.app.transportPreference,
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

    private fun minResolution(a: Resolution, b: Resolution): Resolution =
        if (a.width.toLong() * a.height <= b.width.toLong() * b.height) a else b

    /**
     * True intersection: the result is ALWAYS in `hostSupported ∩ clientSupported`.
     * `preferred` only wins when it is mutually supported; otherwise the best-ranked
     * mutually-supported codec is chosen. Returns `null` when there is no common codec.
     */
    private fun pickVideoCodec(
        hostSupported: Set<com.luminaflex.domain.model.VideoCodec>,
        clientSupported: Set<com.luminaflex.domain.model.VideoCodec>,
        preferred: com.luminaflex.domain.model.VideoCodec,
    ): com.luminaflex.domain.model.VideoCodec? {
        val intersection = hostSupported.intersect(clientSupported)
        if (intersection.isEmpty()) return null
        if (preferred in intersection) return preferred
        return intersection.minByOrNull(::codecRank)
    }

    private fun codecRank(codec: com.luminaflex.domain.model.VideoCodec): Int = when (codec) {
        com.luminaflex.domain.model.VideoCodec.AV1 -> 0
        com.luminaflex.domain.model.VideoCodec.VP9 -> 1
        com.luminaflex.domain.model.VideoCodec.VP8 -> 2
        com.luminaflex.domain.model.VideoCodec.H265 -> 3
        com.luminaflex.domain.model.VideoCodec.H264 -> 4
    }
}
