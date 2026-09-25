package com.lumina.ui.platform

import com.lumina.engine.platform.resolveUploadStagingDirectory

/**
 * iOS recordings root. Matches the path [SessionRecorder] writes to
 * (`<upload-staging>/recordings`).
 */
actual fun resolveRecordingsDirectory(): String = "${resolveUploadStagingDirectory()}/recordings"
