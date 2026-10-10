package com.lumina.domain.config

import com.lumina.domain.model.LuminaConfig

internal expect fun readPlatformEnv(name: String): String?

/**
 * Packager / CI overrides applied after persisted config load (first-run and every launch).
 */
object LuminaConfigDefaults {
    fun apply(config: LuminaConfig): LuminaConfig {
        var out = migrate(config)
        envRelayUrl()?.let { url ->
            out = out.copy(connectivity = out.connectivity.copy(relayUrl = url))
        }
        return out
    }

    /**
     * Version 2: "lock on disconnect" was the default, and a locked screen can't be captured,
     * so a dropped connection locked people out of their own computer. Saved configs still
     * carrying that old default move to doing nothing; any other choice is kept.
     */
    private fun migrate(config: LuminaConfig): LuminaConfig {
        if (config.version >= 2) return config
        val security = if (config.security.onDisconnectAction == com.lumina.domain.model.HostPowerAction.LOCK) {
            config.security.copy(onDisconnectAction = com.lumina.domain.model.HostPowerAction.NONE)
        } else {
            config.security
        }
        return config.copy(version = 2, security = security)
    }

    /** `LUMINA_DEFAULT_RELAY_URL` — e.g. `https://relay.example.com` for staged builds. */
    fun envRelayUrl(): String? = readPlatformEnv("LUMINA_DEFAULT_RELAY_URL")
        ?.trim()
        ?.takeIf { it.isNotEmpty() && (it.startsWith("http://") || it.startsWith("https://")) }
}
