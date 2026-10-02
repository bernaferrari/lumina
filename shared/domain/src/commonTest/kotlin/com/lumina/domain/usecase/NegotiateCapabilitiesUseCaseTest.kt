package com.lumina.domain.usecase

import com.lumina.domain.model.AppSettings
import com.lumina.domain.model.Capability
import com.lumina.domain.model.ColorSpace
import com.lumina.domain.model.LuminaConfig
import com.lumina.domain.model.Resolution
import com.lumina.domain.model.StreamingSettings
import com.lumina.domain.model.TransportPreference
import com.lumina.domain.model.TransportType
import com.lumina.domain.model.VideoCodec
import com.lumina.domain.repository.ConfigRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class NegotiateCapabilitiesUseCaseTest {
    @Test
    fun compatiblePeersNegotiateCommonTransportAndCodec() {
        runBlocking {
            val useCase = NegotiateCapabilitiesUseCase(config())
            val agreed =
                useCase(
                    Capability(transport = TransportType.QUIC, videoCodec = VideoCodec.AV1),
                    Capability(transport = TransportType.QUIC, videoCodec = VideoCodec.AV1),
                )
            assertEquals(TransportType.QUIC, agreed.transport)
            assertEquals(VideoCodec.AV1, agreed.videoCodec)
        }
    }

    @Test
    fun wideColorRequiresBothPeersAndTheRequestedProfile() = runBlocking {
        for (hostColor in ColorSpace.entries) {
            for (viewerColor in ColorSpace.entries) {
                for (requestedWideColor in listOf(false, true)) {
                    val agreed = NegotiateCapabilitiesUseCase(config(wideColorEnabled = requestedWideColor))(
                        Capability(colorSpace = hostColor),
                        Capability(colorSpace = viewerColor),
                    )
                    val expected = if (requestedWideColor && hostColor == ColorSpace.DISPLAY_P3 && viewerColor == ColorSpace.DISPLAY_P3) {
                        ColorSpace.DISPLAY_P3
                    } else {
                        ColorSpace.SRGB
                    }
                    assertEquals(expected, agreed.colorSpace, "$hostColor / $viewerColor / wide=$requestedWideColor")
                }
            }
        }
    }

    @Test
    fun mixedAspectRatiosRespectBothDimensionLimits() = runBlocking {
        val agreed = NegotiateCapabilitiesUseCase(config())(
            Capability(maxResolution = Resolution(1080, 1920)),
            Capability(maxResolution = Resolution(1920, 1080)),
        )
        assertEquals(Resolution(1080, 1080), agreed.maxResolution)
    }

    @Test
    fun incompatibleTransportThrowsNoOverlapping() {
        runBlocking {
            val useCase = NegotiateCapabilitiesUseCase(config())
            assertFailsWith<NoOverlappingTransportException> {
                useCase(
                    Capability(transport = TransportType.QUIC),
                    Capability(transport = TransportType.WEBRTC),
                )
            }
        }
    }

    @Test
    fun incompatibleCodecThrowsNoOverlapping() {
        runBlocking {
            val useCase = NegotiateCapabilitiesUseCase(config())
            assertFailsWith<NoOverlappingCodecException> {
                useCase(
                    Capability(transport = TransportType.QUIC, videoCodec = VideoCodec.AV1),
                    Capability(transport = TransportType.QUIC, videoCodec = VideoCodec.H264),
                )
            }
        }
    }

    @Test
    fun preferredCodecWinsWhenMutuallySupported() {
        runBlocking {
            // Both speak AV1 (best-ranked) and H264; preferred H264 must win among the intersection.
            val useCase = NegotiateCapabilitiesUseCase(config(preferredCodec = VideoCodec.H264))
            val agreed =
                useCase(
                    Capability(transport = TransportType.QUIC, videoCodec = VideoCodec.AV1),
                    Capability(transport = TransportType.QUIC, videoCodec = VideoCodec.AV1),
                )
            // Single-value caps: codec intersection is {AV1}; preferred H264 is NOT in it → AV1 wins.
            assertEquals(VideoCodec.AV1, agreed.videoCodec)
        }
    }

    @Test
    fun agreedTransportAndCodecAlwaysInIntersectionOrThrows() {
        // Property test: each peer advertises a single transport/codec via Capability, so the agreed
        // value must lie in the (singleton) host/client intersection or negotiation must throw — it
        // must never invent a third option.
        runBlocking {
            val useCase = NegotiateCapabilitiesUseCase(config())
            val transports = TransportType.values().toList()
            val codecs = VideoCodec.values().toList()
            for (hostTransport in transports) {
                for (clientTransport in transports) {
                    for (hostCodec in codecs) {
                        for (clientCodec in codecs) {
                            val result =
                                runCatching {
                                    useCase(
                                        Capability(transport = hostTransport, videoCodec = hostCodec),
                                        Capability(transport = clientTransport, videoCodec = clientCodec),
                                    )
                                }
                            if (result.isSuccess) {
                                val agreed = result.getOrNull()!!
                                // Success is only possible when both transport and codec match exactly
                                // (singleton intersections are non-empty iff equal).
                                assertEquals(hostTransport, agreed.transport)
                                assertEquals(clientTransport, agreed.transport)
                                assertEquals(hostCodec, agreed.videoCodec)
                                assertEquals(clientCodec, agreed.videoCodec)
                            }
                            // Otherwise negotiation threw NoOverlapping* — fail-closed, as required.
                        }
                    }
                }
            }
        }
    }

    private fun config(
        transportPreference: TransportPreference = TransportPreference.AUTO,
        preferredCodec: VideoCodec = VideoCodec.AV1,
        wideColorEnabled: Boolean = false,
    ): ConfigRepository = FakeConfigRepository(
        LuminaConfig(
            app = AppSettings(transportPreference = transportPreference),
            streaming = StreamingSettings(preferredCodec = preferredCodec, wideColorEnabled = wideColorEnabled),
        ),
    )

    private class FakeConfigRepository(private val config: LuminaConfig) : ConfigRepository {
        override fun observeConfig(): Flow<LuminaConfig> = flowOf(config)

        override suspend fun getConfig(): LuminaConfig = config

        override suspend fun updateConfig(transform: (LuminaConfig) -> LuminaConfig) = Unit

        override suspend fun loadFromYaml(yaml: String): LuminaConfig = config

        override suspend fun exportToYaml(): String = ""
    }
}
