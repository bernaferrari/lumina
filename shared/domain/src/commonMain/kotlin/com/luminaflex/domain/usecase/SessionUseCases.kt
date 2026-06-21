package com.luminaflex.domain.usecase

import com.luminaflex.domain.model.Capability
import com.luminaflex.domain.model.Resolution
import com.luminaflex.domain.model.StreamQualityProfiles
import com.luminaflex.domain.model.TransportPreference
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.model.toTransportType
import com.luminaflex.domain.repository.ConfigRepository
import org.koin.core.annotation.Factory

@Factory
class NegotiateCapabilitiesUseCase(
    private val configRepository: ConfigRepository,
) {
    suspend operator fun invoke(
        hostCaps: Capability,
        clientCaps: Capability,
    ): Capability {
        val config = configRepository.getConfig()
        val profile = StreamQualityProfiles.resolve(config.streaming)
        val negotiatedResolution = minResolution(hostCaps.maxResolution, clientCaps.maxResolution)
        val profileResolution = minResolution(negotiatedResolution, profile.resolution)
        val negotiatedBitrate = minOf(hostCaps.targetBitrateKbps, clientCaps.targetBitrateKbps, profile.targetBitrateKbps)
        val lockedFps = config.streaming.targetFps.coerceIn(24, 120)
        val negotiatedFps = if (config.streaming.frameRateLock) {
            minOf(hostCaps.maxFps, clientCaps.maxFps, lockedFps)
        } else {
            minOf(hostCaps.maxFps, clientCaps.maxFps, profile.targetFps, lockedFps)
        }
        val negotiatedColor = when {
            hostCaps.colorSpace == clientCaps.colorSpace -> hostCaps.colorSpace
            hostCaps.colorSpace == profile.colorSpace -> hostCaps.colorSpace
            clientCaps.colorSpace == profile.colorSpace -> clientCaps.colorSpace
            else -> com.luminaflex.domain.model.ColorSpace.SRGB
        }
        return Capability(
            transport = pickTransport(
                hostCaps.transport,
                clientCaps.transport,
                config.app.transportPreference,
                config.streaming.preferredTransport,
            ),
            videoCodec = pickVideoCodec(
                hostCaps.videoCodec,
                clientCaps.videoCodec,
                config.streaming.preferredCodec,
            ),
            audioCodec = if (hostCaps.audioCodec == clientCaps.audioCodec) hostCaps.audioCodec else clientCaps.audioCodec,
            bidirectionalAudio = hostCaps.bidirectionalAudio &&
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

    private inline fun <reified T : Enum<T>> pickEnum(
        host: T,
        client: T,
        preferred: T,
    ): T = when {
        host == client -> host
        host == preferred -> host
        client == preferred -> client
        else -> host
    }

    private fun pickTransport(
        host: TransportType,
        client: TransportType,
        preference: TransportPreference,
        legacyPreferred: TransportType,
    ): TransportType {
        if (host == client) return host
        val preferredType = when (preference) {
            TransportPreference.AUTO -> legacyPreferred
            else -> preference.toTransportType()
        }
        return pickEnum(host, client, preferredType)
    }

    private fun pickVideoCodec(
        host: com.luminaflex.domain.model.VideoCodec,
        client: com.luminaflex.domain.model.VideoCodec,
        preferred: com.luminaflex.domain.model.VideoCodec,
    ): com.luminaflex.domain.model.VideoCodec {
        if (host == client) return host
        val candidates = listOf(host, client, preferred)
        return candidates.minByOrNull { codecRank(it) } ?: host
    }

    private fun codecRank(codec: com.luminaflex.domain.model.VideoCodec): Int = when (codec) {
        com.luminaflex.domain.model.VideoCodec.AV1 -> 0
        com.luminaflex.domain.model.VideoCodec.VP9 -> 1
        com.luminaflex.domain.model.VideoCodec.VP8 -> 2
        com.luminaflex.domain.model.VideoCodec.H265 -> 3
        com.luminaflex.domain.model.VideoCodec.H264 -> 4
    }
}