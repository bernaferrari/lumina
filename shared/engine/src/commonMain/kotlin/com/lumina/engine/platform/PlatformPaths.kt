package com.lumina.engine.platform

expect fun resolveHostCertPath(configPath: String): String

/** Directory where files received during a session are saved. */
expect fun resolveIncomingDirectory(): String

/** Cache directory for staging picked files before QUIC upload. */
expect fun resolveUploadStagingDirectory(): String

/** Pre-existing private 0700 cache for genuine folder receipts; never a chosen export destination. */
expect fun resolveFolderReceiveCache(): String

/** Fixed durable receipt journal leaf; native anchored creation/validation owns authority. */
internal expect fun resolveReceivedCatalogRoot(): String
