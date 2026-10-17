package com.lumina.domain.model

import kotlinx.serialization.Serializable

/**
 * User-facing session transport choice. Maps to [TransportType] at connect time;
 * relay paths may coerce (e.g. WebRTC for NAT) unless the user pins QUIC/MOQ explicitly.
 */
@Serializable
enum class TransportPreference {
    /** LAN: negotiate QUIC vs WebRTC from capabilities. Relay: WebRTC (TURN). */
    AUTO,

    /** Low-latency QUIC (LAN / direct). Relay QUIC when host+relay support it. */
    QUIC,

    /** WebRTC — best for relay / browser-style NAT traversal. */
    WEBRTC,

    /** IETF MoQT (cloudflare/moq-rs); not the Lumina QUIC clone. */
    MOQ,
}

fun TransportPreference.toTransportType(): TransportType = when (this) {
    TransportPreference.AUTO -> TransportType.QUIC
    TransportPreference.QUIC -> TransportType.QUIC
    TransportPreference.WEBRTC -> TransportType.WEBRTC
    TransportPreference.MOQ -> TransportType.MOQ
}

fun TransportPreference.isImplemented(): Boolean = true

/**
 * MoQ is experimental and offered only in developer mode. A MOQ choice stored
 * earlier (settings, a per-computer override or lumina.yaml) is not honoured
 * once developer mode is off; the session negotiates as [TransportPreference.AUTO].
 */
fun TransportPreference.availableIn(developerMode: Boolean): TransportPreference =
    if (this == TransportPreference.MOQ && !developerMode) TransportPreference.AUTO else this

/**
 * Transport forced for relay-only sessions (no direct host address).
 * AUTO follows product default (WebRTC + ICE).
 */
fun TransportPreference.forRelaySession(): TransportType = when (this) {
    TransportPreference.QUIC -> TransportType.QUIC
    TransportPreference.WEBRTC -> TransportType.WEBRTC
    TransportPreference.MOQ -> TransportType.MOQ
    TransportPreference.AUTO -> TransportType.WEBRTC
}

/** Label for settings UI. */
fun TransportPreference.userLabel(): String = when (this) {
    TransportPreference.AUTO -> "Automatic"
    TransportPreference.QUIC -> "QUIC (fast LAN)"
    TransportPreference.WEBRTC -> "WebRTC (relay / NAT)"
    TransportPreference.MOQ -> "Media over QUIC (beta)"
}

fun TransportPreference.userDescription(): String = when (this) {
    TransportPreference.AUTO ->
        "Uses QUIC on your local network and WebRTC through the relay — like Chrome Remote Desktop."
    TransportPreference.QUIC ->
        "Direct QUIC to the host. Best on the same Wi‑Fi or Tailscale; may fail through the relay."
    TransportPreference.WEBRTC ->
        "Always WebRTC with STUN/TURN. Use when QUIC is blocked or you connect via 9-digit ID."
    TransportPreference.MOQ ->
        "Media over QUIC (IETF MoQT) for video; input and clipboard use QUIC to the host on the same port. LAN + MoQT relay on 4443 (see docs/MOQ_SMOKE.md)."
}
