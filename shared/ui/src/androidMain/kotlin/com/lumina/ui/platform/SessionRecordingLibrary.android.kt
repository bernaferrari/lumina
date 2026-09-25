package com.lumina.ui.platform

import com.lumina.engine.platform.resolveUploadStagingDirectory

/**
 * Android recordings root. Matches the path [SessionRecorder] writes to
 * (`<upload-staging>/recordings`).
 */
actual fun resolveRecordingsDirectory(): String = "${resolveUploadStagingDirectory()}/recordings"
