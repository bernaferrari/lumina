package com.luminaflex.ui.platform

import com.luminaflex.engine.platform.resolveUploadStagingDirectory

/**
 * iOS recordings root. Matches the path [SessionRecorder] writes to
 * (`<upload-staging>/recordings`).
 */
actual fun resolveRecordingsDirectory(): String =
    "${resolveUploadStagingDirectory()}/recordings"
