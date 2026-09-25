package com.lumina.ui.platform

actual fun exportSessionRecording(recordingDir: String): String? = SessionRecordingExporter.exportToMp4(recordingDir)
