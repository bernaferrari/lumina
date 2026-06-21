package com.luminaflex.domain.config

import com.luminaflex.domain.model.LuminaConfig

/** Minimal YAML hints from `config/default.yaml` (no full parser). */
object LuminaYamlDefaults {
    private val relayUrlPattern = Regex(
        """(?m)^\s*relayUrl:\s*(?:null|["']?(https?://[^\s"'#]+)["']?)\s*$""",
    )

    fun mergeRelayFromYamlText(config: LuminaConfig, yaml: String): LuminaConfig {
        val match = relayUrlPattern.find(yaml) ?: return config
        val value = match.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return config
        if (!config.connectivity.relayUrl.isNullOrBlank()) return config
        return config.copy(connectivity = config.connectivity.copy(relayUrl = value.trimEnd('/')))
    }
}