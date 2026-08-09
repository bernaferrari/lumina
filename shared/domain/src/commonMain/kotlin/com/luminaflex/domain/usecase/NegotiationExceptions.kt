package com.luminaflex.domain.usecase

import com.luminaflex.domain.model.TransportPreference
import com.luminaflex.domain.model.TransportType
import com.luminaflex.domain.model.VideoCodec

/**
 * Thrown when host and client share no mutually-supported transport.
 *
 * Negotiation is a strict intersection: the result must be a transport that BOTH peers can speak.
 * A `preference` may only break ties among mutually-supported options — it can never invent a
 * third transport. When the intersection is empty, connecting is impossible and this is raised
 * rather than silently picking a transport only one side supports.
 */
class NoOverlappingTransportException(
    val hostTransport: TransportType,
    val clientTransport: TransportType,
    val preference: TransportPreference,
) : Exception(
    "No overlapping transport: host=$hostTransport, client=$clientTransport, preference=$preference. " +
        "The peers share no mutually-supported transport.",
)

/**
 * Thrown when host and client share no mutually-supported video codec.
 *
 * Same intersection rule as [NoOverlappingTransportException]: the agreed codec must be speakable
 * by both peers. An empty codec intersection fails closed instead of silently falling back.
 */
class NoOverlappingCodecException(val hostCodec: VideoCodec, val clientCodec: VideoCodec, val preferredCodec: VideoCodec) :
    Exception(
        "No overlapping video codec: host=$hostCodec, client=$clientCodec, preferred=$preferredCodec. " +
            "The peers share no mutually-supported codec.",
    )
