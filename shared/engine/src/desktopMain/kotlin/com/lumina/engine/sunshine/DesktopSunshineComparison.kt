package com.lumina.engine.sunshine

/** Explicit desktop development profile; preserves pairing, endpoint and negotiated codec. */
internal fun desktopSunshineComparisonRequest(request: SunshineStreamRequest, profile: String?): SunshineStreamRequest = when (profile) {
    null, "" -> request
    "moonlight-default" -> request.copy(width = 1280, height = 720, fps = 60, bitrateKbps = 10_000)
    else -> error("Unknown LUMINA_SUNSHINE_COMPARISON profile: use moonlight-default or leave it unset.")
}
