package com.lumina.ui.platform

/** Stream a portable, lossless frame bundle with its timing/format manifest. */
actual fun exportSessionRecording(recordingDir: String): String? = exportSessionRecordingBundle(recordingDir)
