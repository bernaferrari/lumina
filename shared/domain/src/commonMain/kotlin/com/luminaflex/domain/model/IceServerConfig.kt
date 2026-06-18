package com.luminaflex.domain.model

fun ConnectivitySettings.iceServersFromConfig(): List<IceServerConfig> {
    val servers = mutableListOf<IceServerConfig>()
    stunUrls.filter { it.isNotBlank() }.forEach { url ->
        servers.add(IceServerConfig(urls = listOf(url.trim())))
    }
    turnUrl?.takeIf { it.isNotBlank() }?.let { url ->
        servers.add(
            IceServerConfig(
                urls = listOf(url.trim()),
                username = turnUsername?.takeIf { it.isNotBlank() },
                credential = turnCredential?.takeIf { it.isNotBlank() },
            ),
        )
    }
    return servers
}