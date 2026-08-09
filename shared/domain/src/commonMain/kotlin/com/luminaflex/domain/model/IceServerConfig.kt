package com.luminaflex.domain.model

fun ConnectivitySettings.iceServersFromConfig(): List<IceServerConfig> {
    // Prefer the full bootstrap list (udp+tcp+tls TURN) when present.
    val stored =
        iceServers
            .map { server ->
                server.copy(urls = server.urls.map { it.trim() }.filter { it.isNotEmpty() })
            }.filter { it.urls.isNotEmpty() }
    if (stored.isNotEmpty()) return stored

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
