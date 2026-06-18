package com.luminaflex.ui.platform

actual fun exportSessionRecording(recordingDir: String): String? =
    SessionRecordingExporter.exportToMp4(recordingDir)