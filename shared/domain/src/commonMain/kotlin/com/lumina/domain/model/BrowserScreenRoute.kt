package com.lumina.domain.model

import kotlinx.serialization.Serializable

/** A browser owner shares video only. These routing fields never contain its endpoint key. */
@Serializable
data class BrowserScreenRoute(val applicationOrigin: String, val relayOrigin: String, val deviceId: String, val supportCode: String)

@Serializable
enum class PairingAuthorityKind { NATIVE_CERTIFICATE, BROWSER_SCREEN }
