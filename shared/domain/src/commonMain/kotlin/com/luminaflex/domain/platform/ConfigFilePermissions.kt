package com.luminaflex.domain.platform

/**
 * Tightens the OS permissions of the persisted config file to be owner-only
 * (0600 on POSIX). Called right after the config is written so the file — which
 * holds sealed credential blobs — is never world/group readable. Best-effort on
 * platforms without POSIX semantics (no-op where the sandbox already enforces it).
 */
internal expect fun restrictConfigFilePermissions(absolutePath: String)
