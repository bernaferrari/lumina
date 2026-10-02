package com.lumina.domain.model

import kotlinx.serialization.Serializable

/** How the remote stream is encoded — great defaults, full control when you want it. */
@Serializable
enum class StreamQualityPreset {
    /** Smart default: 1080p on most networks, adapts when possible. */
    AUTO,

    /** Best for everyday use — fast, sharp, works everywhere. */
    BALANCED_1080P,

    /** Full 4K for LAN and powerful machines. */
    SHARP_4K,

    /** Apple 5K / ultrawide retina displays. */
    RETINA_5K,

    /** Kept only so older saved configs migrate to 4K + wide color without losing settings. */
    WIDE_P3,
}

@Serializable
enum class ColorSpace {
    SRGB,
    DISPLAY_P3,
}

@Serializable
data class StreamQualityProfile(
    val preset: StreamQualityPreset,
    val resolution: Resolution,
    val targetBitrateKbps: Int,
    val targetFps: Int,
    val colorSpace: ColorSpace,
) {
    val label: String get() =
        when (preset) {
            StreamQualityPreset.AUTO -> "Smart"
            StreamQualityPreset.BALANCED_1080P -> "1080p"
            StreamQualityPreset.SHARP_4K -> "4K"
            StreamQualityPreset.RETINA_5K -> "5K"
            StreamQualityPreset.WIDE_P3 -> "4K"
        }

    val detailLine: String
        get() =
            buildString {
                append("${resolution.width}×${resolution.height}")
                append(" · ${targetBitrateKbps / 1000} Mbps")
                append(" · $targetFps fps")
                if (colorSpace == ColorSpace.DISPLAY_P3) append(" · P3")
            }
}

object StreamQualityProfiles {
    val Auto =
        StreamQualityProfile(
            preset = StreamQualityPreset.AUTO,
            resolution = Resolution.HD_1080P,
            targetBitrateKbps = 12_000,
            targetFps = 60,
            colorSpace = ColorSpace.SRGB,
        )

    val Balanced1080p =
        StreamQualityProfile(
            preset = StreamQualityPreset.BALANCED_1080P,
            resolution = Resolution.HD_1080P,
            targetBitrateKbps = 12_000,
            targetFps = 60,
            colorSpace = ColorSpace.SRGB,
        )

    val Sharp4K =
        StreamQualityProfile(
            preset = StreamQualityPreset.SHARP_4K,
            resolution = Resolution.UHD_4K,
            targetBitrateKbps = 25_000,
            targetFps = 60,
            colorSpace = ColorSpace.SRGB,
        )

    val Retina5K =
        StreamQualityProfile(
            preset = StreamQualityPreset.RETINA_5K,
            resolution = Resolution.UHD_5K,
            targetBitrateKbps = 40_000,
            targetFps = 60,
            colorSpace = ColorSpace.SRGB,
        )

    private val LegacyWideP3 =
        StreamQualityProfile(
            preset = StreamQualityPreset.WIDE_P3,
            resolution = Resolution.UHD_4K,
            targetBitrateKbps = 30_000,
            targetFps = 60,
            colorSpace = ColorSpace.DISPLAY_P3,
        )

    fun forPreset(preset: StreamQualityPreset): StreamQualityProfile = when (preset) {
        StreamQualityPreset.AUTO -> Auto
        StreamQualityPreset.BALANCED_1080P -> Balanced1080p
        StreamQualityPreset.SHARP_4K -> Sharp4K
        StreamQualityPreset.RETINA_5K -> Retina5K
        StreamQualityPreset.WIDE_P3 -> LegacyWideP3
    }

    fun resolve(settings: StreamingSettings): StreamQualityProfile {
        val base =
            when (settings.qualityPreset) {
                StreamQualityPreset.AUTO -> Auto
                StreamQualityPreset.BALANCED_1080P -> Balanced1080p
                StreamQualityPreset.SHARP_4K -> Sharp4K
                StreamQualityPreset.RETINA_5K -> Retina5K
                StreamQualityPreset.WIDE_P3 -> LegacyWideP3
            }
        val colored = if (settings.wideColorEnabled && base.colorSpace != ColorSpace.DISPLAY_P3) {
            base.withHighQualityColor()
        } else {
            base
        }
        val cap = settings.resolutionCap
        val resolution = if (cap == ResolutionCap.NATIVE) {
            colored.resolution
        } else {
            Resolution(minOf(colored.resolution.width, cap.width), minOf(colored.resolution.height, cap.height))
        }
        val requestedFps = if (settings.frameRateLock) settings.targetFps.coerceIn(1, 240) else colored.targetFps
        val fps = minOf(requestedFps, settings.frameRateCap.fps)
        // A smaller picture and cadence need less bandwidth. Keeping the
        // preset's full bitrate would defeat the slower-connection limits.
        val pixelRateRatio =
            (resolution.width.toDouble() * resolution.height * fps) /
                (colored.resolution.width.toDouble() * colored.resolution.height * colored.targetFps)
        return colored.copy(
            resolution = resolution,
            targetFps = fps,
            targetBitrateKbps = (colored.targetBitrateKbps * pixelRateRatio.coerceAtMost(1.0)).toInt().coerceAtLeast(500),
        )
    }

    private fun StreamQualityProfile.withHighQualityColor(): StreamQualityProfile = copy(
        colorSpace = ColorSpace.DISPLAY_P3,
        targetBitrateKbps = (targetBitrateKbps * 1.2).toInt().coerceAtMost(45_000),
    )

    fun clientCapability(settings: StreamingSettings, preferredTransport: TransportType = TransportType.QUIC): Capability {
        val profile = resolve(settings)
        return Capability(
            transport = preferredTransport,
            maxFps = profile.targetFps,
            maxResolution = profile.resolution,
            targetBitrateKbps = profile.targetBitrateKbps,
            colorSpace = profile.colorSpace,
            collaboration = true,
            bidirectionalAudio = true,
            fileTransfer = true,
            clipboardFiles = true,
        )
    }

    fun hostCapability(): Capability = Capability(
        maxFps = 120,
        maxResolution = Resolution.UHD_5K,
        targetBitrateKbps = 45_000,
        // Host discovery does not establish wide-color capture or encoder metadata.
        colorSpace = ColorSpace.SRGB,
        collaboration = true,
        bidirectionalAudio = true,
        fileTransfer = true,
        clipboardFiles = true,
    )

    fun vncClientCapability(): Capability = Capability(
        transport = TransportType.VNC,
        videoCodec = VideoCodec.H264,
        bidirectionalAudio = false,
        bidirectionalVideo = false,
        fileTransfer = true,
        clipboardFiles = false,
        collaboration = false,
        recording = false,
        maxFps = 60,
        maxResolution = Resolution.UHD_5K,
        targetBitrateKbps = 0,
        e2ee = false,
    )

    fun vncHostCapability(): Capability = vncClientCapability()

    fun rdpClientCapability(): Capability = Capability(
        transport = TransportType.RDP,
        videoCodec = VideoCodec.H264,
        bidirectionalAudio = false,
        bidirectionalVideo = false,
        fileTransfer = false,
        clipboardFiles = false,
        collaboration = false,
        recording = false,
        maxFps = 60,
        maxResolution = Resolution.UHD_4K,
        targetBitrateKbps = 0,
        e2ee = false,
    )

    fun rdpHostCapability(): Capability = rdpClientCapability()

    val allPresets: List<StreamQualityPreset> = StreamQualityPreset.entries
}
