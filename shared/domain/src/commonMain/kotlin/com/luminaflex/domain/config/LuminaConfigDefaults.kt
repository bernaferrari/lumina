package com.luminaflex.domain.config

import com.luminaflex.domain.model.LuminaConfig

internal expect fun readPlatformEnv(name: String): String?

/**
 * Packager / CI overrides applied after persisted config load (first-run and every launch).
 */
object LuminaConfigDefaults {
    fun apply(config: LuminaConfig): LuminaConfig {
        var out = config
        envRelayUrl()?.let { url ->
            out = out.copy(connectivity = out.connectivity.copy(relayUrl = url))
        }
        return out
    }

    /** `LUMINA_DEFAULT_RELAY_URL` — e.g. `https://relay.example.com` for staged builds. */
    fun envRelayUrl(): String? =
        readPlatformEnv("LUMINA_DEFAULT_RELAY_URL")
            ?.trim()
            ?.takeIf { it.isNotEmpty() && (it.startsWith("http://") || it.startsWith("https://")) }
}