package com.luminaflex.engine.platform

expect fun resolveHostCertPath(configPath: String): String

/** Directory where files received during a session are saved. */
expect fun resolveIncomingDirectory(): String

/** Cache directory for staging picked files before QUIC upload. */
expect fun resolveUploadStagingDirectory(): String
