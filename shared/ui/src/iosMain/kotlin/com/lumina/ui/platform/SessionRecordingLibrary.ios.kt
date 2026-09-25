package com.lumina.ui.platform

import platform.Foundation.NSHomeDirectory

/**
 * iOS recordings root. Matches the path [SessionRecorder] writes to
 * (`Documents/upload-staging/recordings`). Recordings are user-visible
 * exports, so they stay in `Documents` even though transfer staging now
 * lives in `Library/Caches`.
 */
actual fun resolveRecordingsDirectory(): String = "${NSHomeDirectory()}/Documents/upload-staging/recordings"
